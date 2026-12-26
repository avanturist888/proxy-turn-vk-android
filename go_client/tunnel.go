package main

import (
	"context"
	"fmt"
	"log"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"wg-turn-client/wdttcore/transport"
)

// dtlsHandshakeTimeout — на медленной мобильной сети рукопожатие через relay
// занимает больше стандартных для ядра 8 с.
const dtlsHandshakeTimeout = 20 * time.Second

// clientControl передаёт команды приложения действующему подключению и помнит
// состояние, чтобы его получило и следующее (при смене входа).
type clientControl struct {
	mu        sync.Mutex
	client    *transport.Client
	screenOff bool
	paused    bool
}

func (c *clientControl) attach(client *transport.Client) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.client = client
	client.SetScreenOff(c.screenOff)
	client.SetPaused(c.paused)
}

func (c *clientControl) detach(client *transport.Client) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.client == client {
		c.client = nil
	}
}

func (c *clientControl) setScreenOff(off bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.screenOff = off
	if c.client != nil {
		c.client.SetScreenOff(off)
	}
}

func (c *clientControl) setPaused(paused bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.paused = paused
	if c.client != nil {
		c.client.SetPaused(paused)
	}
}

func (c *clientControl) networkChanged() {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.client != nil {
		c.client.NetworkChanged()
	}
}

// configHandler получает конфиг туннеля и держит то, что на нём поднято, до
// отмены ctx.
type configHandler func(ctx context.Context, client *transport.Client, conf transport.TunnelConfig)

// runTunnel держит одно подключение до отмены ctx или до ErrWorkersStopped.
// Возвращается, когда остановлено и всё, что поднял onConfig.
func runTunnel(ctx context.Context, cfg transport.ClientConfig, listen string, control *clientControl, onConfig configHandler) error {
	ctx, cancel := context.WithCancel(ctx)
	var side sync.WaitGroup
	defer side.Wait()
	defer cancel()

	var client *transport.Client
	cfg.OnConfig = func(conf transport.TunnelConfig) {
		side.Add(1)
		go func() {
			defer side.Done()
			onConfig(ctx, client, conf)
		}()
	}
	client, err := transport.NewClient(ctx, cfg)
	if err != nil {
		return err
	}
	var conn net.PacketConn // в raw-режиме пакеты даёт TUN, локальный сокет не нужен
	if !cfg.RawMode {
		if conn, err = listenUDP(listen); err != nil {
			return fmt.Errorf("слушатель %s: %w", listen, err)
		}
		defer conn.Close()
	}
	control.attach(client)
	defer control.detach(client)
	return client.Run(ctx, conn)
}

// appConfigHandler отдаёт конфиг приложению (оно поднимает VPN само), а в режиме
// SOCKS поднимает WireGuard и прокси внутри процесса.
func appConfigHandler(tunSock string, socks *socksOptions) configHandler {
	return func(ctx context.Context, client *transport.Client, conf transport.TunnelConfig) {
		if conf.RawIP != "" {
			printConfigBox("═ RAW Конфиг ═", []string{
				"IP = " + conf.RawIP, "DNS = " + conf.RawDNS, fmt.Sprintf("MTU = %d", conf.RawMTU),
			})
			attachAppTUN(ctx, client, tunSock)
			return
		}
		wgConf := withDefaultMTU(conf.WireGuard)
		printConfigBox(" WireGuard Конфиг ", strings.Split(wgConf, "\n"))
		if err := os.WriteFile("wg-turn.conf", []byte(wgConf+"\n"), 0600); err != nil {
			log.Printf("[КОНФИГ] Ошибка сохранения: %v", err)
		} else {
			log.Println("[КОНФИГ] Сохранён в wg-turn.conf")
		}
		if socks == nil {
			return
		}
		dev, tnet, err := startUserspaceWireGuard(wgConf)
		if err != nil {
			log.Printf("[SOCKS] Ошибка userspace WG: %v", err)
			return
		}
		defer dev.Close()
		server, err := openSocks(*socks, netstackDial(tnet))
		if err != nil {
			log.Printf("[SOCKS] Сервер остановлен: %v", err)
			return
		}
		defer server.Close()
		select {
		case <-ctx.Done():
		case <-server.done:
			log.Printf("[SOCKS] Сервер остановлен: %v", server.err)
		}
	}
}

func attachAppTUN(ctx context.Context, client *transport.Client, sock string) {
	if sock == "" {
		log.Println("[RAW] Ошибка: -tun-fd-sock не указан")
		return
	}
	log.Println("[RAW] Ожидание TUN fd от Android...")
	for attempt := 1; ; attempt++ {
		tun, err := recvTunFD(ctx, sock)
		if err == nil {
			rawDiagf("recvTunFD успешен на попытке #%d", attempt)
			if err := client.AttachTUN(tun); err != nil {
				_ = tun.Close()
				log.Printf("[RAW] Ошибка подключения TUN: %v", err)
				return
			}
			log.Println("[RAW] TUN подключён, трафик пошёл")
			return
		}
		if ctx.Err() != nil {
			rawDiagf("recvTunFD: ctx отменён, прекращаю попытки")
			return
		}
		rawDiagf("recvTunFD попытка #%d неудачна: %v (повтор через 200мс)", attempt, err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(200 * time.Millisecond):
		}
	}
}

// printConfigBox печатает конфиг в рамке, по которой его находит приложение.
func printConfigBox(title string, lines []string) {
	var b strings.Builder
	fmt.Fprintf(&b, "\n╔═════════════%s═════════════╗\n", title)
	for _, line := range lines {
		fmt.Fprintf(&b, "║ %-44s ║\n", line)
	}
	b.WriteString("╚══════════════════════════════════════════════╝\n")
	fmt.Print(b.String())
}

func withDefaultMTU(conf string) string {
	if strings.Contains(conf, "MTU =") {
		return conf
	}
	var out []string
	for _, line := range strings.Split(conf, "\n") {
		out = append(out, line)
		if strings.TrimSpace(line) == "[Interface]" {
			out = append(out, "MTU = 1280")
		}
	}
	return strings.Join(out, "\n")
}
