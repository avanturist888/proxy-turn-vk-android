package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"wg-turn-client/wdttcore/failover"
	"wg-turn-client/wdttcore/transport"
)

// Переключение без участия приложения, в режиме SOCKS: приложения ходят в один
// и тот же локальный порт, а под ним меняются входы VK и, если не работает ни
// один, резервный носитель — внешний SOCKS5. TUN здесь нет вовсе, а порт в
// каждый момент держит ровно один носитель. В режиме VPN конфиг WireGuard и TUN
// принадлежат приложению, поэтому вход там меняет оно.

const (
	// От обрыва до резервного носителя должно пройти меньше 20 с, даже если
	// каждая проверка и каждый вход молча висят до своего срока:
	//   отказ входа замечен    exitCheckEvery + exitProbeTimeout + exitCheckRetry + exitProbeTimeout = 10,5 с
	//   перебраны все входы    switchBudget                                                          =  7 с
	//   носитель сменён        carrierHealthEvery и запуск резервного                                ≈  1 с
	exitCheckEvery     = 4 * time.Second
	exitCheckRetry     = 500 * time.Millisecond
	exitCheckFails     = 2
	carrierHealthEvery = 500 * time.Millisecond

	// activateTimeout — срок на креды, рукопожатие, конфиг и проверку выхода.
	activateTimeout = 45 * time.Second
	// switchBudget — срок перебора всех входов после отказа работавшего, когда
	// есть резервный носитель: ждать медленный вход, сидя без связи, незачем. Из
	// него restoreTimeout — последняя попытка вернуться на отказавший вход.
	switchBudget   = 7 * time.Second
	restoreTimeout = 2 * time.Second
	// standbyProbeTimeout — проверка неактивного входа: креды и рукопожатие.
	standbyProbeTimeout = 20 * time.Second

	vkCarrierName = "vk-turn"
)

// failoverPlan — файл -failover-config. В нём пароли: хранить в приватной папке.
type failoverPlan struct {
	Entries      []failoverEntry    `json:"entries"`
	Fallbacks    []fallbackEndpoint `json:"fallbacks"`
	ProbeTargets []string           `json:"probe_targets"` // host:port; пусто — по умолчанию

	base transport.ClientConfig
}

// failoverEntry — вход; незаданные пароль и ссылки берутся из флагов.
type failoverEntry struct {
	ID       string   `json:"id"`
	Name     string   `json:"name"`
	Peer     string   `json:"peer"` // host:port
	Password string   `json:"password"`
	Hashes   []string `json:"hashes"`
	Priority int      `json:"priority"` // меньше — предпочтительнее
}

// fallbackEndpoint — резервный носитель, которым управляет кто-то другой.
type fallbackEndpoint struct {
	ID       string `json:"id"`
	Type     string `json:"type"` // socks5
	Address  string `json:"address"`
	Username string `json:"username"`
	Password string `json:"password"`
	Priority int    `json:"priority"` // среди резервных; VK всегда первый
}

func loadFailoverPlan(path string, base transport.ClientConfig) (failoverPlan, error) {
	plan := failoverPlan{base: base}
	raw, err := os.ReadFile(path)
	if err != nil {
		return plan, err
	}
	if json.Unmarshal(raw, &plan) != nil {
		return plan, errors.New("файл повреждён") // текст ошибки JSON мог бы процитировать пароль
	}
	if len(plan.Entries) == 0 {
		return plan, errors.New("нет ни одного входа")
	}
	ids := map[string]bool{vkCarrierName: true}
	unique := func(id string) error {
		if id == "" || ids[id] {
			return fmt.Errorf("пустой или повторный id %q", id)
		}
		ids[id] = true
		return nil
	}
	for i := range plan.Entries {
		e := &plan.Entries[i]
		if err := unique(e.ID); err != nil {
			return plan, err
		}
		if e.Password == "" {
			e.Password = base.Password
		}
		if len(e.Hashes) == 0 || base.VkAuthMode == "teams" {
			e.Hashes = base.Hashes
		}
		if e.Peer == "" || e.Password == "" || len(e.Hashes) == 0 {
			return plan, fmt.Errorf("вход %q: нужны peer, пароль и ссылки", e.ID)
		}
	}
	for _, f := range plan.Fallbacks {
		if err := unique(f.ID); err != nil {
			return plan, err
		}
		if f.Type != "socks5" || f.Address == "" {
			return plan, fmt.Errorf("носитель %q: поддерживается только socks5 с address", f.ID)
		}
	}
	if len(plan.ProbeTargets) == 0 {
		plan.ProbeTargets = defaultExitTargets
	}
	return plan, nil
}

func (e failoverEntry) clientConfig(base transport.ClientConfig) transport.ClientConfig {
	base.Peer, base.Password, base.Hashes = e.Peer, e.Password, e.Hashes
	return base
}

// runFailover держит связь по плану до отмены ctx.
func runFailover(ctx context.Context, plan failoverPlan, listen string, socks socksOptions, control *clientControl) error {
	vk := &vkTurnCarrier{
		entries: plan.Entries,
		open: func(ctx context.Context, e failoverEntry) (*entryTunnel, error) {
			return openEntryTunnel(ctx, e.clientConfig(plan.base), listen, control)
		},
		standby: func(ctx context.Context, e failoverEntry) error {
			client, err := transport.NewClient(ctx, e.clientConfig(plan.base))
			if err != nil {
				return err
			}
			_, err = client.Ping(inBackground(ctx))
			return err
		},
		socks: socks, probe: exitProbe{targets: plan.ProbeTargets}, networkUp: deviceOnline,
	}
	supervisor, err := newCarrierSupervisor(vk, plan.Fallbacks, failover.SupervisorConfig{NetworkUp: deviceOnline})
	if err != nil {
		return err
	}
	return supervisor.Run(ctx)
}

// newCarrierSupervisor собирает носители; cfg задаёт темп (в тестах — ускоренный).
func newCarrierSupervisor(vk *vkTurnCarrier, fallbacks []fallbackEndpoint, cfg failover.SupervisorConfig) (*failover.CarrierSupervisor, error) {
	cfg.Carriers = []failover.Carrier{vk}
	vk.hasFallback = len(fallbacks) > 0
	if cfg.HealthInterval == 0 {
		cfg.HealthInterval = carrierHealthEvery
	}
	for _, f := range fallbacks {
		carrier, err := newFallbackSocksCarrier(f, vk.socks, vk.probe)
		if err != nil {
			return nil, err
		}
		cfg.Carriers = append(cfg.Carriers, carrier)
	}
	// Носитель VK поднимается, пока не переберёт все входы.
	cfg.StartTimeout = time.Duration(len(vk.entries))*activateTimeout + 10*time.Second
	// Свои короткие сроки есть у самих проверок; этот — для проверки
	// остановленного VK, где нужны новые креды каждого входа.
	cfg.ProbeTimeout = time.Duration(len(vk.entries))*standbyProbeTimeout + 5*time.Second
	cfg.OnEvent = func(e failover.Event) { logFailover("носитель", e) }
	return failover.NewCarrierSupervisor(cfg)
}

func logFailover(what string, e failover.Event) {
	switch e.Kind {
	case failover.EventSwitched:
		if e.From != "" && e.From != e.To {
			log.Printf("[РЕЗЕРВ] %s: %s → %s", what, e.From, e.To)
		} else {
			log.Printf("[РЕЗЕРВ] %s: работает %s", what, e.To)
		}
	case failover.EventFailed:
		log.Printf("[РЕЗЕРВ] %s %s не работает (%s)", what, e.From, diagnosisCode(e.Err))
	case failover.EventExhausted:
		log.Printf("[РЕЗЕРВ] %s: не работает ни один вариант", what)
	case failover.EventRecovered:
		log.Printf("[РЕЗЕРВ] %s: %s снова работает", what, e.To)
	case failover.EventStuck:
		log.Printf("[РЕЗЕРВ] %s %s не остановился, другой не запускаю", what, e.From)
	}
}

// ─── VK TURN ───

// entryTunnel — поднятое подключение к одному входу.
type entryTunnel struct {
	dial  dialContext
	close func() // возвращается, когда всё остановлено
}

// openEntryTunnel подключается к входу и поднимает WireGuard внутри процесса.
// ctx ограничивает только подключение: дальше туннель живёт до close.
func openEntryTunnel(ctx context.Context, cfg transport.ClientConfig, listen string, control *clientControl) (*entryTunnel, error) {
	runCtx, stop := context.WithCancel(context.WithoutCancel(ctx))
	ready := make(chan dialContext, 1)
	wgFailed := make(chan error, 1)
	done := make(chan struct{})
	var runErr error
	go func() {
		defer close(done)
		runErr = runTunnel(runCtx, cfg, listen, control, func(ctx context.Context, _ *transport.Client, conf transport.TunnelConfig) {
			dev, tnet, err := startUserspaceWireGuard(conf.WireGuard)
			if err != nil {
				wgFailed <- err
				return
			}
			defer dev.Close()
			ready <- netstackDial(tnet)
			<-ctx.Done()
		})
	}()
	closeTunnel := func() {
		stop()
		<-done
	}
	var err error
	select {
	case dial := <-ready:
		return &entryTunnel{dial: dial, close: closeTunnel}, nil
	case err = <-wgFailed:
		closeTunnel()
	case <-done:
		stop()
		err = runErr
	case <-ctx.Done():
		closeTunnel()
		err = ctx.Err()
	}
	return nil, err
}

// vkTurnCarrier — носитель через TURN-серверы VK со списком входов. Входы
// перебирает EntryChain; об отказе носитель сообщает, только когда не работает
// ни один.
type vkTurnCarrier struct {
	entries   []failoverEntry
	open      func(ctx context.Context, e failoverEntry) (*entryTunnel, error)
	standby   func(ctx context.Context, e failoverEntry) error // проверка без туннеля
	socks     socksOptions
	probe     exitProbe
	networkUp func() bool
	timing    failover.ChainConfig // только сроки; нулевые — обычные

	hasFallback bool // есть носитель, на который можно уйти

	// Только для горутины EntryChain.
	working string // последний рабочий вход
	lost    string // он же, если отказал, а замены ещё нет

	run    atomic.Pointer[vkCarrierRun]
	tunnel atomic.Pointer[entryTunnel] // меняет только горутина EntryChain
}

type vkCarrierRun struct {
	chain  *failover.EntryChain
	server *socksServer
	stop   context.CancelFunc
	done   chan struct{}
}

func (c *vkTurnCarrier) Name() string  { return vkCarrierName }
func (c *vkTurnCarrier) Priority() int { return 0 }

func (c *vkTurnCarrier) chainConfig(onEvent func(failover.Event)) failover.ChainConfig {
	cfg := c.timing
	cfg.Entries = nil
	for _, e := range c.entries {
		cfg.Entries = append(cfg.Entries, failover.EntrySpec{ID: e.ID, Name: e.Name, Host: e.Peer, Priority: e.Priority})
	}
	cfg.Activate = c.activate
	cfg.ExitProbe = func(ctx context.Context) error { return c.probe.check(ctx, c.dial) }
	cfg.EntryProbe = func(ctx context.Context, spec failover.EntrySpec) error {
		return c.standby(ctx, c.entry(spec.ID))
	}
	cfg.NetworkUp = c.networkUp
	cfg.OnEvent = onEvent
	if cfg.ProbeInterval == 0 {
		cfg.ProbeInterval = exitCheckEvery
	}
	if cfg.RetryInterval == 0 {
		cfg.RetryInterval = exitCheckRetry
	}
	if cfg.FailThreshold == 0 {
		cfg.FailThreshold = exitCheckFails
	}
	// Проверка выхода ограничена exitProbeTimeout; этот срок — для EntryProbe.
	cfg.ProbeTimeout = standbyProbeTimeout
	return cfg
}

func (c *vkTurnCarrier) entry(id string) failoverEntry {
	for _, e := range c.entries {
		if e.ID == id {
			return e
		}
	}
	return failoverEntry{}
}

// dial — выход через действующий вход.
func (c *vkTurnCarrier) dial(ctx context.Context, network, address string) (net.Conn, error) {
	t := c.tunnel.Load()
	if t == nil {
		return nil, errors.New("вход переключается")
	}
	return t.dial(ctx, network, address)
}

func (c *vkTurnCarrier) closeTunnel() {
	if t := c.tunnel.Swap(nil); t != nil {
		t.close()
	}
}

// noteEvent следит, ищет ли EntryChain замену отказавшему входу.
func (c *vkTurnCarrier) noteEvent(e failover.Event) {
	switch {
	case e.Kind == failover.EventSwitched:
		c.working, c.lost = e.To, ""
	case e.Kind == failover.EventFailed && e.From == c.working:
		c.lost = c.working
	}
}

// activateLimit — срок перехода на вход. При первом запуске и добровольном
// возврате спешить некуда.
func (c *vkTurnCarrier) activateLimit(id string) time.Duration {
	others := time.Duration(len(c.entries) - 1)
	switch {
	case !c.hasFallback || c.lost == "":
		return activateTimeout
	case others == 0: // единственный вход EntryChain пробует дважды
		return switchBudget / 2
	case id == c.lost:
		return restoreTimeout
	}
	return (switchBudget - restoreTimeout) / others
}

// activate переводит носитель на вход. Прежний останавливается первым: два
// подключения разом заняли бы вдвое больше relay из квоты VK. Вход считается
// рабочим, только когда через него виден интернет.
func (c *vkTurnCarrier) activate(ctx context.Context, spec failover.EntrySpec) error {
	c.closeTunnel()
	ctx, cancel := context.WithTimeout(ctx, c.activateLimit(spec.ID))
	defer cancel()
	t, err := c.open(ctx, c.entry(spec.ID))
	if err != nil {
		return err
	}
	for range 3 { // первые пакеты нового туннеля иногда теряются
		if err = c.probe.check(ctx, t.dial); err == nil {
			c.tunnel.Store(t)
			return nil
		}
		if ctx.Err() != nil {
			break
		}
	}
	t.close()
	return fmt.Errorf("нет выхода через вход: %w", err)
}

func (c *vkTurnCarrier) Start(ctx context.Context) error {
	if c.run.Load() != nil {
		return errors.New("носитель уже запущен")
	}
	c.working, c.lost = "", ""
	settled := make(chan error, 1)
	chain, err := failover.NewEntryChain(c.chainConfig(func(e failover.Event) {
		logFailover("вход", e)
		c.noteEvent(e)
		var outcome error
		switch e.Kind {
		case failover.EventSwitched:
		case failover.EventExhausted:
			outcome = fmt.Errorf("%w: %w", failover.ErrChainExhausted, e.Err)
		default:
			return
		}
		select {
		case settled <- outcome:
		default:
		}
	}))
	if err != nil {
		return err
	}
	server, err := openSocks(c.socks, c.dial)
	if err != nil {
		return err
	}
	runCtx, stop := context.WithCancel(context.WithoutCancel(ctx))
	run := &vkCarrierRun{chain: chain, server: server, stop: stop, done: make(chan struct{})}
	go func() {
		defer close(run.done)
		_ = chain.Run(runCtx)
		c.closeTunnel()
	}()
	c.run.Store(run)
	select {
	case err := <-settled:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (c *vkTurnCarrier) Stop(ctx context.Context) error {
	run := c.run.Load()
	if run == nil {
		return nil
	}
	run.stop()
	if err := run.server.Shutdown(ctx); err != nil {
		return err
	}
	select {
	case <-run.done:
		c.run.Store(nil)
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Probe у работающего носителя повторяет вывод EntryChain: выход проверяет она
// сама, а пока она переходит на другой вход, списывать носитель рано. У
// остановленного достаточно одного отвечающего входа.
func (c *vkTurnCarrier) Probe(ctx context.Context) error {
	if run := c.run.Load(); run != nil {
		return run.chain.Err()
	}
	var err error
	for _, e := range c.entries {
		entryCtx, cancel := context.WithTimeout(ctx, standbyProbeTimeout)
		err = c.standby(entryCtx, e)
		cancel()
		if err == nil {
			return nil
		}
	}
	return err
}

func (c *vkTurnCarrier) Health() failover.CarrierHealth {
	run := c.run.Load()
	if run == nil {
		return failover.CarrierHealth{}
	}
	err := run.chain.Err()
	return failover.CarrierHealth{Failed: err != nil, Err: err}
}

// ─── Резервный SOCKS5 ───

// fallbackSocksCarrier отдаёт тот же локальный порт, но через внешний SOCKS5.
type fallbackSocksCarrier struct {
	id       string
	priority int
	socks    socksOptions
	upstream dialContext
	probe    exitProbe

	mu     sync.Mutex
	server *socksServer
}

func newFallbackSocksCarrier(f fallbackEndpoint, socks socksOptions, probe exitProbe) (*fallbackSocksCarrier, error) {
	dial, err := socksDial(f.Address, f.Username, f.Password)
	if err != nil {
		return nil, err
	}
	return &fallbackSocksCarrier{
		id: f.ID, priority: 1 + max(0, f.Priority), socks: socks, upstream: dial, probe: probe,
	}, nil
}

func (c *fallbackSocksCarrier) Name() string  { return c.id }
func (c *fallbackSocksCarrier) Priority() int { return c.priority }

func (c *fallbackSocksCarrier) Start(ctx context.Context) error {
	if err := c.probe.check(ctx, c.upstream); err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.server != nil {
		return errors.New("носитель уже запущен")
	}
	server, err := openSocks(c.socks, c.upstream)
	if err != nil {
		return err
	}
	c.server = server
	return nil
}

func (c *fallbackSocksCarrier) Stop(ctx context.Context) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.server == nil {
		return nil
	}
	if err := c.server.Shutdown(ctx); err != nil {
		return err
	}
	c.server = nil
	return nil
}

func (c *fallbackSocksCarrier) Probe(ctx context.Context) error {
	return c.probe.check(ctx, c.upstream)
}

func (c *fallbackSocksCarrier) Health() failover.CarrierHealth { return failover.CarrierHealth{} }
