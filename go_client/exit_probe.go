package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"syscall"
	"time"

	"golang.org/x/net/proxy"
)

var defaultExitTargets = []string{"one.one.one.one:443", "dns.google:443"}

const exitProbeTimeout = 3 * time.Second

// exitProbe проверяет, что через соединение доступен интернет за пределами входа.
// Доказательство — TLS-рукопожатие с проверкой сертификата: просто открытое
// TCP-соединение мог бы изобразить и сам прокси.
type exitProbe struct {
	targets []string    // host:port; достаточно одного ответившего
	tls     *tls.Config // nil — обычная проверка; задаётся в тестах
}

func (p exitProbe) check(ctx context.Context, dial dialContext) error {
	if len(p.targets) == 0 {
		return errors.New("не заданы адреса проверки выхода")
	}
	ctx, cancel := context.WithTimeout(ctx, exitProbeTimeout)
	defer cancel()
	results := make(chan error, len(p.targets))
	for _, target := range p.targets {
		go func() { results <- p.handshake(ctx, dial, target) }()
	}
	var err error
	for range p.targets {
		if err = <-results; err == nil {
			return nil
		}
	}
	return err
}

func (p exitProbe) handshake(ctx context.Context, dial dialContext, target string) error {
	host, _, err := net.SplitHostPort(target)
	if err != nil {
		return err
	}
	conn, err := dial(ctx, "tcp", target)
	if err != nil {
		return err
	}
	defer conn.Close()
	conf := &tls.Config{}
	if p.tls != nil {
		conf = p.tls.Clone()
	}
	conf.ServerName = host
	return tls.Client(conn, conf).HandshakeContext(ctx)
}

// socksDial соединяет через внешний SOCKS5; имена разрешает он же.
func socksDial(address, user, pass string) (dialContext, error) {
	var auth *proxy.Auth
	if user != "" {
		auth = &proxy.Auth{User: user, Password: pass}
	}
	d, err := proxy.SOCKS5("tcp", address, auth, transportDialer(exitProbeTimeout))
	if err != nil {
		return nil, err
	}
	return d.(proxy.ContextDialer).DialContext, nil
}

// deviceOnline — есть ли у устройства маршрут наружу. Пакетов не шлёт.
func deviceOnline() bool {
	for _, address := range []string{"192.0.2.1:9", "[2001:db8::1]:9"} {
		conn, err := net.Dial("udp", address)
		if err == nil {
			_ = conn.Close()
			return true
		}
		if !errors.Is(err, syscall.ENETUNREACH) && !errors.Is(err, syscall.EHOSTUNREACH) {
			return true // причина не в отсутствии маршрута: судить о сети нельзя
		}
	}
	return false
}

func printJSON(out io.Writer, v any) error {
	enc := json.NewEncoder(out)
	enc.SetEscapeHTML(false)
	return enc.Encode(v)
}
