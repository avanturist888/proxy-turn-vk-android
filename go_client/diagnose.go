package main

import (
	"context"
	"errors"
	"net"
	"strings"
	"time"

	"wg-turn-client/wdttcore/transport"
)

// chainDiagnosis проверяет цепочку по звеньям, не запуская туннель: сеть → DNS →
// TURN-креды VK → вход → выход. Устройство к паролю не привязывается: вход
// проверяется рукопожатием или stateless-пробой, см. transport.Client.Ping.
type chainDiagnosis struct {
	client      transport.ClientConfig
	exitTargets []string // пусто — выход не проверять
	exitSocks   string   // SOCKS5 работающего туннеля; пусто — напрямую

	// Подменяются в тестах.
	online func() bool
	lookup func(ctx context.Context, host string) ([]net.IP, error)
	ping   func(ctx context.Context) error
	exit   exitProbe
}

type chainStep struct {
	ID    string `json:"id"` // network, dns, vk_turn, entry, exit
	State string `json:"state"`
	RTTMs int64  `json:"rtt_ms,omitempty"`
	Code  string `json:"code,omitempty"`
	Via   string `json:"via,omitempty"` // только exit: tunnel или direct
}

type chainReport struct {
	Version int `json:"version"`
	// Verdict — ok или первое отказавшее звено: no_network, dns_failed,
	// vk_failed, entry_unreachable, exit_unreachable, bad_config.
	Verdict string      `json:"verdict"`
	Peer    string      `json:"peer"`
	Steps   []chainStep `json:"steps"`
}

const (
	stepOK      = "ok"
	stepFailed  = "failed"
	stepSkipped = "skipped"

	// diagnoseDNSName — имя, без которого не получить TURN-креды.
	diagnoseDNSName = "login.vk.ru"
	// pingCredsStream — слот кэша, которым пользуется transport.Client.Ping:
	// креды, полученные отдельным шагом, он не запрашивает заново.
	pingCredsStream = 999_990
)

func (d chainDiagnosis) run(ctx context.Context) chainReport {
	report := chainReport{Version: 1, Verdict: "ok", Peer: d.client.Peer}
	fail := func(verdict string) {
		if report.Verdict == "ok" {
			report.Verdict = verdict
		}
	}
	// После первого отказа звенья дальше по цепочке проверять нечем.
	step := func(id, verdict string, timeout time.Duration, check func(context.Context) error) {
		s := chainStep{ID: id, State: stepSkipped}
		if report.Verdict == "ok" {
			s = timedStep(ctx, id, timeout, check)
			if s.State == stepFailed {
				fail(verdict)
			}
		}
		report.Steps = append(report.Steps, s)
	}

	online, lookup, ping := d.online, d.lookup, d.ping
	if online == nil {
		online = deviceOnline
	}
	if lookup == nil {
		lookup = lookupIP
	}
	step("network", "no_network", time.Second, func(context.Context) error {
		if !online() {
			return errors.New("network is unreachable")
		}
		return nil
	})
	step("dns", "dns_failed", 8*time.Second, func(ctx context.Context) error {
		_, err := lookup(ctx, diagnoseDNSName)
		return err
	})
	client, err := transport.NewClient(ctx, d.client)
	if err != nil {
		fail("bad_config")
	}
	step("vk_turn", "vk_failed", 40*time.Second, func(ctx context.Context) error {
		var err error
		for _, hash := range d.client.Hashes {
			if _, _, _, err = transport.GetCreds(ctx, hash, pingCredsStream, d.client.VkAuthMode); err == nil {
				return nil
			}
		}
		return err
	})
	if ping == nil {
		ping = func(ctx context.Context) error {
			_, err := client.Ping(ctx)
			return err
		}
	}
	step("entry", "entry_unreachable", 25*time.Second, ping)
	if len(d.exitTargets) > 0 {
		s := d.checkExit(ctx)
		report.Steps = append(report.Steps, s)
		// Прямой выход о туннеле ничего не говорит: там, где он закрыт, туннель и нужен.
		if s.State == stepFailed && s.Via == "tunnel" {
			fail("exit_unreachable")
		}
	}
	return report
}

func (d chainDiagnosis) checkExit(ctx context.Context) chainStep {
	dial, via := dialContext(transportDialer(exitProbeTimeout).DialContext), "direct"
	if d.exitSocks != "" {
		via = "tunnel"
		var err error
		if dial, err = socksDial(d.exitSocks, "", ""); err != nil {
			return chainStep{ID: "exit", State: stepFailed, Code: "bad_config", Via: via}
		}
	}
	probe := d.exit
	probe.targets = d.exitTargets
	s := timedStep(ctx, "exit", exitProbeTimeout, func(ctx context.Context) error { return probe.check(ctx, dial) })
	s.Via = via
	return s
}

func timedStep(ctx context.Context, id string, timeout time.Duration, check func(context.Context) error) chainStep {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	started := time.Now()
	if err := check(ctx); err != nil {
		return chainStep{ID: id, State: stepFailed, Code: diagnosisCode(err)}
	}
	return chainStep{ID: id, State: stepOK, RTTMs: time.Since(started).Milliseconds()}
}

// diagnosisCode сводит ошибку к короткому коду: тексты чужих ошибок могут
// содержать адреса и токены, в отчёт они не попадают.
func diagnosisCode(err error) string {
	var anonDisabled *transport.AnonCallsDisabledError
	var unavailable *transport.CallUnavailableError
	var dns *net.DNSError
	var timeout net.Error
	switch {
	case errors.As(err, &anonDisabled):
		return "vk_anon_disabled"
	case errors.As(err, &unavailable):
		return "vk_call_dead"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &timeout) && timeout.Timeout():
		return "timeout"
	case errors.As(err, &dns):
		return "dns"
	}
	text := strings.ToLower(err.Error())
	for _, known := range []struct{ phrase, code string }{
		{"captcha", "captcha"},
		{"quota", "turn_quota"},
		{"rate limit", "rate_limit"},
		{"flood", "rate_limit"},
		{"wrap_auth_timeout", "no_handshake"},
		{"certificate", "bad_certificate"},
		{"lookup", "dns"},
		{"refused", "refused"},
		{"unreachable", "unreachable"},
		{"timeout", "timeout"},
		{"deadline", "timeout"},
		{"account auth", "account_login"},
	} {
		if strings.Contains(text, known.phrase) {
			return known.code
		}
	}
	return "error"
}
