package main

import (
	"bytes"
	"context"
	"errors"
	"net"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/pion/turn/v5"

	"wg-turn-client/wdttcore/transport"
)

func startTURN(t *testing.T) string {
	t.Helper()
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv, err := turn.NewServer(turn.ServerConfig{
		Realm: "test",
		AuthHandler: func(ra *turn.RequestAttributes) (string, []byte, bool) {
			return ra.Username, turn.GenerateAuthKey("u", "test", "p"), ra.Username == "u"
		},
		PacketConnConfigs: []turn.PacketConnConfig{{
			PacketConn: pc,
			RelayAddressGenerator: &turn.RelayAddressGeneratorStatic{
				RelayAddress: net.IPv4(127, 0, 0, 1), Address: "127.0.0.1",
			},
			PermissionHandler: func(net.Addr, net.IP) bool { return true },
		}},
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = srv.Close() })
	return pc.LocalAddr().String()
}

func testDiagnosis(link string) chainDiagnosis {
	return chainDiagnosis{
		client: transport.ClientConfig{
			Peer: "127.0.0.1:9", Password: "topsecret", Hashes: []string{link}, VkAuthMode: "account",
		},
		online: func() bool { return true },
		lookup: func(context.Context, string) ([]net.IP, error) { return []net.IP{net.IPv4(192, 0, 2, 1)}, nil },
		ping:   func(context.Context) error { return nil },
	}
}

func states(r chainReport) string {
	var out []string
	for _, s := range r.Steps {
		out = append(out, s.ID+"="+s.State)
	}
	return strings.Join(out, " ")
}

func TestDiagnoseHealthyChainThroughTunnel(t *testing.T) {
	const link = "DiagnoseHealthyLink"
	inet := startInternet(t)
	transport.InjectTurnCreds(link, "u", "p", []string{startTURN(t)})
	tunnel, err := openSocks(socksOptions{addr: "127.0.0.1:0"}, newLink(inet, true).dial)
	if err != nil {
		t.Fatal(err)
	}
	defer tunnel.Close()
	d := testDiagnosis(link)
	d.exit, d.exitTargets, d.exitSocks = inet.probe, inet.probe.targets, tunnel.ln.Addr().String()
	r := d.run(context.Background())
	if r.Verdict != "ok" || states(r) != "network=ok dns=ok vk_turn=ok entry=ok exit=ok" || r.Steps[4].Via != "tunnel" {
		t.Fatalf("%+v", r)
	}
	var out bytes.Buffer
	if err := printJSON(&out, r); err != nil || strings.Count(out.String(), "\n") != 1 || strings.Contains(out.String(), "topsecret") {
		t.Fatalf("%v %s", err, out.String())
	}

	tunnel.Close() // туннель лёг, звенья до входа живы
	if r := d.run(context.Background()); r.Verdict != "exit_unreachable" {
		t.Fatalf("%+v", r)
	}
	// Прямой выход закрыт — это не отказ цепочки.
	d.exitSocks, d.exitTargets = "", []string{"127.0.0.1:9"}
	if r := d.run(context.Background()); r.Verdict != "ok" || r.Steps[4].State != stepFailed || r.Steps[4].Via != "direct" {
		t.Fatalf("%+v", r)
	}
}

// Настоящий Client.Ping: TURN отвечает, а сервера за ним нет.
func TestDiagnoseEntryUnreachableThroughRealTURN(t *testing.T) {
	captureLog(t)
	const link = "DiagnoseDeadEntryLink"
	transport.InjectTurnCreds(link, "u", "p", []string{startTURN(t)})
	d := testDiagnosis(link)
	d.ping = nil
	d.client.NoDTLS = true // stateless-проба QWDTT-DIAG/1
	ctx, cancel := context.WithTimeout(context.Background(), 2*1e9)
	defer cancel()
	r := d.run(ctx)
	if r.Verdict != "entry_unreachable" || states(r) != "network=ok dns=ok vk_turn=ok entry=failed" || r.Steps[3].Code != "timeout" {
		t.Fatalf("%+v", r)
	}
}

func TestDiagnoseStopsAtFirstBrokenLink(t *testing.T) {
	var asked atomic.Int32
	count := func(err error) func(context.Context) error {
		return func(context.Context) error { asked.Add(1); return err }
	}
	d := testDiagnosis("DiagnoseOfflineLink")
	d.online = func() bool { return false }
	d.ping = count(nil)
	if r := d.run(context.Background()); r.Verdict != "no_network" || states(r) != "network=failed dns=skipped vk_turn=skipped entry=skipped" {
		t.Fatalf("%+v", r)
	}
	d.online = func() bool { return true }
	d.lookup = func(context.Context, string) ([]net.IP, error) { return nil, &net.DNSError{Err: "x", IsNotFound: true} }
	if r := d.run(context.Background()); r.Verdict != "dns_failed" || r.Steps[1].Code != "dns" {
		t.Fatalf("%+v", r)
	}
	if asked.Load() != 0 {
		t.Fatal("вход проверялся после отказа предыдущего звена")
	}
	bad := testDiagnosis("DiagnoseBadConfigLink")
	bad.client.Password = ""
	if r := bad.run(context.Background()); r.Verdict != "bad_config" {
		t.Fatalf("%+v", r)
	}
}

func TestDiagnosisCodeHidesForeignText(t *testing.T) {
	for _, c := range []struct {
		err  error
		want string
	}{
		{&transport.AnonCallsDisabledError{Code: 960}, "vk_anon_disabled"},
		{&transport.CallUnavailableError{Code: 9000}, "vk_call_dead"},
		{context.DeadlineExceeded, "timeout"},
		{errors.New("WRAP_AUTH_TIMEOUT: x"), "no_handshake"},
		{errors.New("https://host/?token=secret"), "error"},
	} {
		if got := diagnosisCode(c.err); got != c.want {
			t.Errorf("%v: %q, want %q", c.err, got, c.want)
		}
	}
}
