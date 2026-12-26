package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/armon/go-socks5"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

// dialContext открывает соединение через туннель. Имена разрешает он же: у
// каждого пути свой DNS.
type dialContext func(ctx context.Context, network, address string) (net.Conn, error)

// tunnelNames оставляет имена неразрешёнными: их получит dialContext.
type tunnelNames struct{}

func (tunnelNames) Resolve(ctx context.Context, _ string) (context.Context, net.IP, error) {
	return ctx, nil, nil
}

// ipv4OnlyRule отклоняет CONNECT на IPv6 (клиент часто пробует AAAA первым).
type ipv4OnlyRule struct{}

func (ipv4OnlyRule) Allow(ctx context.Context, req *socks5.Request) (context.Context, bool) {
	if req == nil || req.DestAddr == nil {
		return ctx, true
	}
	ip := req.DestAddr.IP
	if ip != nil && ip.To4() == nil {
		return ctx, false
	}
	return ctx, true
}

type socksLogFilter struct{}

func (socksLogFilter) Write(p []byte) (n int, err error) {
	msg := string(p)
	if isBenignSocksNoise(msg) {
		return len(p), nil
	}
	log.Print(strings.TrimRight(msg, "\r\n"))
	return len(p), nil
}

func isBenignSocksNoise(msg string) bool {
	lower := strings.ToLower(msg)
	if strings.Contains(lower, "blocked by rules") {
		return true
	}
	if strings.Contains(lower, "ipv6") {
		return true
	}
	// Connect to [2001:…] / ::ffff:… / no route на v6
	if strings.Contains(msg, "[") && strings.Contains(msg, "]") && strings.Contains(msg, ":") {
		if strings.Contains(lower, "no route") || strings.Contains(lower, "connect to") {
			return true
		}
	}
	if strings.Contains(msg, "::") && (strings.Contains(lower, "no route") || strings.Contains(lower, "failed")) {
		return true
	}
	return false
}

// netstackDial соединяет через WireGuard внутри процесса. Только IPv4: туннель
// без IPv6-маршрутов.
func netstackDial(tnet *netstack.Net) dialContext {
	return func(ctx context.Context, network, address string) (net.Conn, error) {
		host, port, err := net.SplitHostPort(address)
		if err != nil {
			return nil, err
		}
		addrs := []string{host}
		if net.ParseIP(host) == nil {
			if addrs, err = tnet.LookupContextHost(ctx, host); err != nil {
				return nil, err
			}
		}
		for _, a := range addrs {
			if ip := net.ParseIP(a); ip != nil && ip.To4() != nil {
				return tnet.DialContext(ctx, network, net.JoinHostPort(a, port))
			}
		}
		return nil, fmt.Errorf("no IPv4 addresses for %s", host)
	}
}

type socksOptions struct {
	addr string
	auth bool
	user string
	pass string
}

const (
	// socksHandshakeTimeout — срок, за который приложение должно прислать запрос.
	socksHandshakeTimeout = 30 * time.Second
	// socksDialTimeout — срок исходящего соединения вместе с согласованием
	// SOCKS5 у внешнего прокси.
	socksDialTimeout = 30 * time.Second
)

// socksServer — локальный SOCKS5 поверх туннеля.
type socksServer struct {
	ln     net.Listener
	ctx    context.Context // отменён, когда сервер закрывают: обрывает исходящие соединения
	cancel context.CancelFunc
	done   chan struct{} // закрыт, когда приём соединений прекращён
	err    error         // причина; читать после done
	idle   chan struct{} // закрыт, когда после done завершились и все обработчики

	handlers sync.WaitGroup // увеличивает только горутина приёма

	mu     sync.Mutex
	closed bool
	conns  map[net.Conn]struct{} // и от приложений, и исходящие
}

func openSocks(opts socksOptions, dial dialContext) (*socksServer, error) {
	ln, err := net.Listen("tcp", opts.addr)
	if err != nil {
		return nil, fmt.Errorf("listen %s: %w", opts.addr, err)
	}
	s := &socksServer{ln: ln, done: make(chan struct{}), idle: make(chan struct{}), conns: map[net.Conn]struct{}{}}
	s.ctx, s.cancel = context.WithCancel(context.Background())
	log.Printf("[SOCKS] listening %s", ln.Addr())
	go func() {
		s.accept(opts, dial)
		close(s.done)
		s.handlers.Wait()
		close(s.idle)
	}()
	return s, nil
}

func (s *socksServer) accept(opts socksOptions, dial dialContext) {
	for {
		conn, err := s.ln.Accept()
		if err != nil {
			s.err = err
			return
		}
		if !s.track(conn) {
			return
		}
		s.handlers.Add(1)
		go func() {
			defer s.handlers.Done()
			defer s.release(conn)
			s.serve(conn, opts, dial)
		}()
	}
}

// serve обслуживает одно соединение приложения. Исходящее соединение живёт не
// дольше его и не дольше сервера.
func (s *socksServer) serve(conn net.Conn, opts socksOptions, dial dialContext) {
	var remote net.Conn
	defer func() {
		if remote != nil {
			s.release(remote)
		}
	}()
	conf := &socks5.Config{
		Resolver: tunnelNames{},
		Rules:    ipv4OnlyRule{},
		Logger:   log.New(socksLogFilter{}, "", 0),
		// Контекст библиотеки не отменяется никогда, поэтому он не используется.
		Dial: func(_ context.Context, network, address string) (net.Conn, error) {
			_ = conn.SetDeadline(time.Time{}) // запрос получен
			ctx, cancel := context.WithTimeout(s.ctx, socksDialTimeout)
			defer cancel()
			c, err := dial(ctx, network, address)
			if err != nil {
				return nil, err
			}
			if !s.track(c) {
				return nil, net.ErrClosed
			}
			remote = c
			return c, nil
		},
	}
	if opts.auth {
		conf.Credentials = socks5.StaticCredentials{opts.user: opts.pass}
	}
	server, err := socks5.New(conf)
	if err != nil {
		log.Printf("[SOCKS] %v", err)
		return
	}
	_ = conn.SetDeadline(time.Now().Add(socksHandshakeTimeout))
	_ = server.ServeConn(conn)
}

// track берёт соединение на учёт; false — сервер закрыт, и соединение тоже.
func (s *socksServer) track(conn net.Conn) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		_ = conn.Close()
		return false
	}
	s.conns[conn] = struct{}{}
	return true
}

func (s *socksServer) release(conn net.Conn) {
	_ = conn.Close()
	s.mu.Lock()
	delete(s.conns, conn)
	s.mu.Unlock()
}

// Shutdown освобождает порт, обрывает соединения и незавершённые исходящие
// попытки и ждёт все обработчики. Повторный вызов допустим.
func (s *socksServer) Shutdown(ctx context.Context) error {
	s.cancel()
	s.mu.Lock()
	s.closed = true
	for conn := range s.conns {
		_ = conn.Close()
	}
	s.mu.Unlock()
	_ = s.ln.Close()
	select {
	case <-s.idle:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// Close — Shutdown без срока.
func (s *socksServer) Close() { _ = s.Shutdown(context.Background()) }
