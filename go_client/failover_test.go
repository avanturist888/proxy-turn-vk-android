package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"wg-turn-client/wdttcore/failover"
	"wg-turn-client/wdttcore/transport"
)

// internet — «адрес за пределами входа» с настоящим TLS.
type internet struct {
	addr  string
	probe exitProbe
}

func startInternet(t *testing.T) internet {
	t.Helper()
	srv := httptest.NewTLSServer(http.NotFoundHandler())
	t.Cleanup(srv.Close)
	srv.Config.ErrorLog = nil
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	return internet{
		addr:  srv.Listener.Addr().String(),
		probe: exitProbe{targets: []string{"example.com:443"}, tls: &tls.Config{RootCAs: pool}},
	}
}

// link — путь в интернет, который можно оборвать.
type link struct {
	net  internet
	up   atomic.Bool
	mute atomic.Bool // не отвечает и не отказывает
	uses atomic.Int32
}

func (l *link) dial(ctx context.Context, network, _ string) (net.Conn, error) {
	if l.mute.Load() {
		<-ctx.Done()
		return nil, ctx.Err()
	}
	if !l.up.Load() {
		return nil, errors.New("путь оборван")
	}
	l.uses.Add(1)
	return (&net.Dialer{}).DialContext(ctx, network, l.net.addr)
}

func newLink(inet internet, up bool) *link {
	l := &link{net: inet}
	l.up.Store(up)
	return l
}

func freeAddr(t *testing.T, network string) string {
	t.Helper()
	if network == "udp" {
		c, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		return c.LocalAddr().String()
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	return ln.Addr().String()
}

func eventually(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for end := time.Now().Add(10 * time.Second); !ok(); time.Sleep(5 * time.Millisecond) {
		if time.Now().After(end) {
			t.Fatalf("не дождались: %s", what)
		}
	}
}

func TestExitProbe(t *testing.T) {
	inet := startInternet(t)
	good := newLink(inet, true)
	if err := inet.probe.check(context.Background(), good.dial); err != nil {
		t.Fatal(err)
	}
	// Открытое соединение без доверенного сертификата выходом не считается.
	untrusted := exitProbe{targets: inet.probe.targets, tls: &tls.Config{RootCAs: x509.NewCertPool()}}
	if untrusted.check(context.Background(), good.dial) == nil {
		t.Fatal("принят недоверенный сертификат")
	}
	if inet.probe.check(context.Background(), newLink(inet, false).dial) == nil {
		t.Fatal("оборванный путь признан рабочим")
	}
}

// Весь путь: отказ входа → запасной вход → отказ всех входов → резервный SOCKS5 →
// тихий возврат. Приложения всё время ходят в один локальный порт.
func TestFailoverThroughEntriesToFallbackAndBack(t *testing.T) {
	captureLog(t)
	inet := startInternet(t)
	links := map[string]*link{"main": newLink(inet, true), "spare": newLink(inet, true)}
	upstreamLink := newLink(inet, true)
	upstream, err := openSocks(socksOptions{addr: "127.0.0.1:0", auth: true, user: "u", pass: "p"}, upstreamLink.dial)
	if err != nil {
		t.Fatal(err)
	}
	defer upstream.Close()

	var open, maxOpen atomic.Int32
	var mu sync.Mutex
	var order []string
	vk := &vkTurnCarrier{
		entries: []failoverEntry{{ID: "spare", Priority: 2}, {ID: "main", Priority: 1}},
		open: func(_ context.Context, e failoverEntry) (*entryTunnel, error) {
			mu.Lock()
			order = append(order, e.ID)
			mu.Unlock()
			if !links[e.ID].up.Load() {
				return nil, errors.New("вход недоступен")
			}
			maxOpen.Store(max(maxOpen.Load(), open.Add(1)))
			return &entryTunnel{dial: links[e.ID].dial, close: func() { open.Add(-1) }}, nil
		},
		standby: func(_ context.Context, e failoverEntry) error {
			if !links[e.ID].up.Load() {
				return errors.New("вход недоступен")
			}
			return nil
		},
		socks: socksOptions{addr: freeAddr(t, "tcp")}, probe: inet.probe,
		timing: failover.ChainConfig{
			ProbeInterval: 20 * time.Millisecond, RetryInterval: 5 * time.Millisecond,
			MinStay: time.Hour, // возврат внутри цепочки здесь не проверяется
		},
	}
	supervisor, err := newCarrierSupervisor(vk,
		[]fallbackEndpoint{{ID: "backup", Type: "socks5", Address: upstream.ln.Addr().String(), Username: "u", Password: "p"}},
		failover.SupervisorConfig{
			HealthInterval: 5 * time.Millisecond, ProbeInterval: 20 * time.Millisecond, RetryInterval: 5 * time.Millisecond,
			MinStay: 50 * time.Millisecond, ProbePrimaryInterval: 10 * time.Millisecond,
		})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	runDone := make(chan error, 1)
	go func() { runDone <- supervisor.Run(ctx) }()

	local, err := socksDial(vk.socks.addr, "", "")
	if err != nil {
		t.Fatal(err)
	}
	worksVia := func(carrier string, l *link) func() bool {
		return func() bool {
			before := l.uses.Load()
			return supervisor.Snapshot().Active == carrier &&
				inet.probe.check(context.Background(), local) == nil && l.uses.Load() > before
		}
	}

	eventually(t, "работа через основной вход", worksVia(vkCarrierName, links["main"]))
	links["main"].up.Store(false)
	eventually(t, "переход на запасной вход", worksVia(vkCarrierName, links["spare"]))
	if n := upstreamLink.uses.Load(); n != 0 {
		t.Fatalf("резервный носитель задействован (%d), хотя запасной вход жив", n)
	}
	mu.Lock()
	if len(order) != 2 || order[0] != "main" || order[1] != "spare" {
		t.Fatalf("порядок входов: %v", order)
	}
	mu.Unlock()

	links["spare"].up.Store(false)
	eventually(t, "переход на резервный носитель", worksVia("backup", upstreamLink))
	if open.Load() != 0 || vk.run.Load() != nil {
		t.Fatal("носитель VK не остановлен, а резервный уже работает")
	}

	links["main"].up.Store(true)
	eventually(t, "возврат на VK", worksVia(vkCarrierName, links["main"]))
	if maxOpen.Load() != 1 {
		t.Fatalf("одновременно открыто туннелей: %d", maxOpen.Load())
	}

	cancel()
	if err := <-runDone; !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if open.Load() != 0 {
		t.Fatal("туннель остался после остановки")
	}
	ln, err := net.Listen("tcp", vk.socks.addr)
	if err != nil {
		t.Fatalf("локальный порт не освобождён: %v", err)
	}
	_ = ln.Close()
}

// Вход с живым подключением, но без интернета за ним, рабочим не считается.
func TestEntryWithoutExitIsRejected(t *testing.T) {
	inet := startInternet(t)
	closed := false
	vk := &vkTurnCarrier{
		entries: []failoverEntry{{ID: "a"}}, probe: inet.probe,
		open: func(context.Context, failoverEntry) (*entryTunnel, error) {
			return &entryTunnel{dial: newLink(inet, false).dial, close: func() { closed = true }}, nil
		},
	}
	if err := vk.activate(context.Background(), failover.EntrySpec{ID: "a"}); err == nil || !closed || vk.tunnel.Load() != nil {
		t.Fatalf("err=%v closed=%t", err, closed)
	}
}

// Худший случай с рабочими сроками и настоящими часами: VK молча пропадает сразу
// после успешной проверки, и каждая проверка и каждый вход висят до конца своего
// срока. Все входы должны быть испробованы, а связь — вернуться быстрее 20 с.
func TestSilentOutageReachesFallbackWithin20s(t *testing.T) {
	if testing.Short() {
		t.Skip("идёт в реальном времени")
	}
	captureLog(t)
	inet := startInternet(t)
	vkLink, upstreamLink := newLink(inet, true), newLink(inet, true)
	upstream, err := openSocks(socksOptions{addr: "127.0.0.1:0"}, upstreamLink.dial)
	if err != nil {
		t.Fatal(err)
	}
	defer upstream.Close()

	var mu sync.Mutex
	var cutAt time.Time
	var tried []string
	step := func(what string) {
		mu.Lock()
		defer mu.Unlock()
		if !cutAt.IsZero() {
			tried = append(tried, what)
			t.Logf("%5.1f с: %s", time.Since(cutAt).Seconds(), what)
		}
	}
	vk := &vkTurnCarrier{
		entries: []failoverEntry{{ID: "a", Priority: 1}, {ID: "b", Priority: 2}, {ID: "c", Priority: 3}},
		open: func(ctx context.Context, e failoverEntry) (*entryTunnel, error) {
			step(e.ID)
			if vkLink.mute.Load() {
				<-ctx.Done()
				return nil, ctx.Err()
			}
			return &entryTunnel{dial: vkLink.dial, close: func() {}}, nil
		},
		standby: func(context.Context, failoverEntry) error { return errors.New("вход недоступен") },
		socks:   socksOptions{addr: freeAddr(t, "tcp")}, probe: inet.probe,
	}
	supervisor, err := newCarrierSupervisor(vk,
		[]fallbackEndpoint{{ID: "backup", Type: "socks5", Address: upstream.ln.Addr().String()}}, failover.SupervisorConfig{})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	runDone := make(chan error, 1)
	go func() { runDone <- supervisor.Run(ctx) }()
	defer func() {
		cancel()
		<-runDone
	}()
	local, err := socksDial(vk.socks.addr, "", "")
	if err != nil {
		t.Fatal(err)
	}

	eventually(t, "работа через VK", func() bool { return supervisor.Snapshot().Active == vkCarrierName })
	// Дождаться очередной проверки выхода: обрыв сразу после неё замечают позже всего.
	checked := vkLink.uses.Load()
	eventually(t, "проверка выхода", func() bool { return vkLink.uses.Load() > checked })
	time.Sleep(100 * time.Millisecond)
	mu.Lock()
	cutAt = time.Now()
	mu.Unlock()
	vkLink.mute.Store(true)

	for inet.probe.check(ctx, local) != nil || upstreamLink.uses.Load() == 0 {
		if time.Since(cutAt) > time.Minute {
			t.Fatal("связь не вернулась")
		}
		time.Sleep(20 * time.Millisecond)
	}
	took := time.Since(cutAt)
	step("связь через резервный носитель")
	mu.Lock()
	defer mu.Unlock()
	if want := []string{"b", "c", "a", "связь через резервный носитель"}; !slices.Equal(tried, want) {
		t.Fatalf("ход событий %v, ожидался %v", tried, want)
	}
	if took >= 20*time.Second {
		t.Fatalf("связь вернулась через %v", took)
	}
}

// Короткие сроки действуют, только пока ищется замена отказавшему входу.
func TestActivateLimit(t *testing.T) {
	event := func(kind failover.EventKind, from, to string) failover.Event {
		return failover.Event{Kind: kind, From: from, To: to}
	}
	entries := []failoverEntry{{ID: "a"}, {ID: "b"}, {ID: "c"}}
	c := &vkTurnCarrier{entries: entries, hasFallback: true}
	check := func(when, id string, want time.Duration) {
		t.Helper()
		if got := c.activateLimit(id); got != want {
			t.Errorf("%s: %s за %v, ожидалось %v", when, id, got, want)
		}
	}
	c.noteEvent(event(failover.EventFailed, "a", ""))
	check("первый запуск", "b", activateTimeout)
	c.noteEvent(event(failover.EventSwitched, "", "b"))
	c.noteEvent(event(failover.EventFailed, "a", ""))
	check("неудачный возврат", "b", activateTimeout)
	c.noteEvent(event(failover.EventFailed, "b", ""))
	check("отказ входа", "b", restoreTimeout)
	check("отказ входа", "a", (switchBudget-restoreTimeout)/2)
	c.hasFallback = false
	check("уйти некуда", "a", activateTimeout)
	c.hasFallback = true
	c.noteEvent(event(failover.EventSwitched, "b", "c"))
	check("замена найдена", "a", activateTimeout)
	c.entries = entries[2:]
	c.noteEvent(event(failover.EventFailed, "c", ""))
	check("единственный вход", "c", switchBudget/2)
}

// Внешний SOCKS5 принял соединение и замолчал посреди согласования.
func TestFallbackStopInterruptsSilentUpstream(t *testing.T) {
	captureLog(t)
	inet := startInternet(t)
	upstream, err := openSocks(socksOptions{addr: "127.0.0.1:0"}, newLink(inet, true).dial)
	if err != nil {
		t.Fatal(err)
	}
	address := upstream.ln.Addr().String()
	carrier, err := newFallbackSocksCarrier(fallbackEndpoint{ID: "backup", Address: address},
		socksOptions{addr: freeAddr(t, "tcp")}, inet.probe)
	if err != nil {
		t.Fatal(err)
	}
	if err := carrier.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	upstream.Close()
	silent, err := net.Listen("tcp", address)
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()

	// Один клиент ждёт исходящего соединения, другой не прислал и приветствия.
	var clients []net.Conn
	for range 2 {
		conn, err := net.Dial("tcp", carrier.socks.addr)
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		clients = append(clients, conn)
	}
	// Приветствие без входа и CONNECT 192.0.2.1:443.
	if _, err := clients[0].Write([]byte{5, 1, 0, 5, 1, 0, 1, 192, 0, 2, 1, 1, 187}); err != nil {
		t.Fatal(err)
	}
	outgoing, err := silent.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer outgoing.Close()
	_ = outgoing.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.ReadFull(outgoing, make([]byte, 3)); err != nil { // согласование началось
		t.Fatal(err)
	}

	started := time.Now()
	if err := carrier.Stop(context.Background()); err != nil {
		t.Fatal(err)
	}
	if took := time.Since(started); took >= time.Second {
		t.Fatalf("остановка заняла %v", took)
	}
	for name, conn := range map[string]net.Conn{"исходящее": outgoing, "клиента": clients[0], "молчащего клиента": clients[1]} {
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		_, err := io.Copy(io.Discard, conn)
		var timeout net.Error
		if errors.As(err, &timeout) && timeout.Timeout() {
			t.Errorf("соединение %s пережило остановку", name)
		}
	}
	eventually(t, "завершение горутин SOCKS5", func() bool {
		stacks := make([]byte, 1<<20)
		stacks = stacks[:runtime.Stack(stacks, true)]
		return !bytes.Contains(stacks, []byte("socksServer")) && !bytes.Contains(stacks, []byte("go-socks5")) &&
			!bytes.Contains(stacks, []byte("internal/socks"))
	})
}

func TestSocksServerCloseDropsConnections(t *testing.T) {
	inet := startInternet(t)
	server, err := openSocks(socksOptions{addr: "127.0.0.1:0"}, newLink(inet, true).dial)
	if err != nil {
		t.Fatal(err)
	}
	dial, err := socksDial(server.ln.Addr().String(), "", "")
	if err != nil {
		t.Fatal(err)
	}
	conn, err := dial(context.Background(), "tcp", "example.com:443")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	server.Close()
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	var timeout net.Error
	if _, err := conn.Read(make([]byte, 1)); err == nil || errors.As(err, &timeout) && timeout.Timeout() {
		t.Fatalf("соединение пережило остановку: %v", err)
	}
}

func TestLoadFailoverPlan(t *testing.T) {
	base := transport.ClientConfig{Password: "flag-pass", Hashes: []string{"flag-hash"}, VkAuthMode: "anonymous"}
	load := func(body string) (failoverPlan, error) {
		path := filepath.Join(t.TempDir(), "plan.json")
		if err := os.WriteFile(path, []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
		return loadFailoverPlan(path, base)
	}
	plan, err := load(`{"entries":[{"id":"a","peer":"a.example:1"},{"id":"b","peer":"b.example:2","password":"own","hashes":["h"]}],
		"fallbacks":[{"id":"x","type":"socks5","address":"127.0.0.1:1"}]}`)
	if err != nil {
		t.Fatal(err)
	}
	a, b := plan.Entries[0].clientConfig(plan.base), plan.Entries[1].clientConfig(plan.base)
	if a.Password != "flag-pass" || a.Hashes[0] != "flag-hash" || b.Password != "own" || b.Hashes[0] != "h" || b.Peer != "b.example:2" {
		t.Fatalf("a=%+v b=%+v", a, b)
	}
	if len(plan.ProbeTargets) == 0 {
		t.Fatal("нет адресов проверки выхода")
	}
	for name, body := range map[string]string{
		"без входов":            `{}`,
		"вход без адреса":       `{"entries":[{"id":"a"}]}`,
		"повторный id":          `{"entries":[{"id":"a","peer":"a:1"},{"id":"a","peer":"b:1"}]}`,
		"незнакомый носитель":   `{"entries":[{"id":"a","peer":"a:1"}],"fallbacks":[{"id":"x","type":"wat","address":"b:1"}]}`,
		"повреждённый документ": `{"entries":[{"password":"topsecret"`,
	} {
		if _, err := load(body); err == nil {
			t.Errorf("%s: принято", name)
		}
	}
}
