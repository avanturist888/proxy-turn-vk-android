package main

import (
	"bufio"
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"

	"wg-turn-client/wdttcore/transport"
)

// Потоков в группе и всего; то же округление делает приложение (GoWorkerCount.kt).
const (
	workersPerGroup = 9
	maxWorkers      = 108

	defaultAccountPerHash = 8
)

const teamsLinkPlaceholder = "vkteams"

func main() {
	log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)

	host := flag.String("turn", "", "переопределить IP TURN")
	port := flag.String("port", "", "переопределить порт TURN")
	listen := flag.String("listen", "127.0.0.1:9000", "локальный адрес")
	vkHash := flag.String("vk", "", "хеши VK-звонков (через запятую)")
	peerAddr := flag.String("peer", "", "адрес:порт VPS сервера")
	numW := flag.Int("n", workersPerGroup, "количество воркеров")
	accountPerHash := flag.Int("account-per-hash", defaultAccountPerHash, "потоков на одну ссылку в режиме аккаунта VK (1-10; квота VK — 10)")
	pingOnly := flag.Bool("ping-only", false, "запустить только замер задержки и выйти")

	deviceID := flag.String("device-id", "unknown", "уникальный ID устройства")
	connPassword := flag.String("password", "", "пароль подключения")
	captchaMode := flag.String("captcha-mode", "auto", "режим обхода капчи (auto/wv/rjs)")
	vkAuthMode := flag.String("vk-auth", "anonymous", "режим VK авторизации (account/anonymous/teams — VK Teams без ссылки на звонок)")
	vkAnonPath := flag.String("vk-anon-path", "vkcalls", "анонимный путь VK TURN (vkcalls/legacy)")
	vkCredsFile := flag.String("vk-creds-file", "", "файл с TURN кредами от аккаунта VK")
	goDNS := flag.String("go-dns", "yandex", "DNS для VK (operator/yandex/cloudflare/google, doh-yandex/doh-cloudflare/doh-google, custom:IP или doh:URL)")
	dnsFallback := flag.String("dns-fallback", "", "DNS текущей сети (оператора/роутера) через запятую — запасной для -go-dns, основной для -go-dns operator")
	obfsMode := flag.String("obfs", "audio", "режим обфускации (audio/video/unified)")
	teamsCache := flag.String("teams-cache", "", "файл кэша кредов VK Teams (только -vk-auth teams)")
	checkHashes := flag.Bool("check-hashes", false, "проверить VK-хеши и выйти")
	connMode := flag.String("mode", "vpn", "режим клиента (vpn|socks|rawtun)")
	socksAddr := flag.String("socks", "127.0.0.1:1080", "локальный SOCKS5 (только -mode socks)")
	socksAuth := flag.Bool("socks-auth", false, "требовать логин и пароль SOCKS5")
	socksUser := flag.String("socks-user", "", "логин SOCKS5")
	socksPass := flag.String("socks-pass", "", "пароль SOCKS5")
	noDTLS := flag.Bool("notls", false, "прямой режим: RTP-obfs AEAD без DTLS поверх TURN (нужен сервер с -listen-direct)")
	turnTCP := flag.Bool("turn-tcp", false, "соединяться с TURN-relay по TCP вместо UDP (обход UDP-душения на некоторых сетях)")
	tunFdSock := flag.String("tun-fd-sock", "", "unix-сокет для получения TUN fd от Android (только -mode rawtun)")

	failoverFile := flag.String("failover-config", "", "JSON с запасными входами и резервными носителями (только -mode socks)")
	diagnose := flag.Bool("diagnose-chain", false, "проверить цепочку по звеньям, напечатать JSON-отчёт и выйти")
	diagnoseExit := flag.String("diagnose-exit", "", "адреса host:port через запятую для проверки выхода (-diagnose-chain)")
	diagnoseSocks := flag.String("diagnose-socks", "", "проверять выход через этот SOCKS5, то есть через работающий туннель")
	remoteConfig := registerRemoteConfigFlags()

	flag.Parse()

	if remoteConfig.requested() {
		os.Exit(remoteConfig.run(os.Stdin, os.Stdout))
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	bridge := newAppBridge(os.Stdout)
	control := &clientControl{}
	watchSignals(ctx, cancel)

	activeConnMode := strings.ToLower(strings.TrimSpace(*connMode))
	if activeConnMode != "socks" && activeConnMode != "rawtun" {
		activeConnMode = "vpn"
	}
	var socks *socksOptions
	if activeConnMode == "socks" {
		if *socksAuth {
			if *socksUser == "" || *socksPass == "" {
				log.Fatal("[SOCKS] Для авторизации нужны логин и пароль")
			}
			if len(*socksUser) > 255 || len(*socksPass) > 255 {
				log.Fatal("[SOCKS] Логин и пароль должны быть не длиннее 255 байт")
			}
		}
		socks = &socksOptions{addr: *socksAddr, auth: *socksAuth, user: *socksUser, pass: *socksPass}
	}

	setupGlobalResolver(*goDNS, parseDNSFallback(*dnsFallback))
	if *diagnose {
		bridge = nil // отчёт печатается без вопросов пользователю
	} else {
		go readAppCommands(os.Stdin, cancel, bridge, control)
	}
	transport.SetPlatformHooks(platformHooks(bridge, *teamsCache))
	activeCaptchaMode := transport.SetCaptchaMode(*captchaMode)
	authMode := coreAuthMode(*vkAuthMode, *vkAnonPath)
	if err := loadVkCredsFile(*vkCredsFile); err != nil {
		log.Fatalf("[КЛИЕНТ] Ошибка чтения vk-creds-file: %v", err)
	}

	hashes := transport.ParseHashes(*vkHash)
	if authMode == "teams" {
		// Звонок клиент создаёт сам, переданные ссылки не используются.
		hashes = []string{teamsLinkPlaceholder}
	}
	log.Printf("[КЛИЕНТ] VK auth mode: %s", authMode)

	if *checkHashes {
		if len(hashes) == 0 {
			log.Fatal("[CHECK] Нужен -vk со списком хешей")
		}
		log.Printf("[КЛИЕНТ] Captcha mode: %s", activeCaptchaMode)
		runHashChecks(ctx, hashes, authMode)
		return
	}

	cfg := transport.ClientConfig{
		Peer: *peerAddr, Password: *connPassword, DeviceID: *deviceID,
		Hashes: hashes, VkAuthMode: authMode,
		Workers: requestedWorkers(*numW, authMode), AccountWorkersPerHash: *accountPerHash,
		ObfsMode: transport.NormalizeObfsMode(*obfsMode),
		NoDTLS:   *noDTLS, RawMode: activeConnMode == "rawtun",
		TurnHost: *host, TurnPort: *port, TurnTCP: *turnTCP,
		DTLSHandshakeTimeout: dtlsHandshakeTimeout,
	}

	if *diagnose {
		d := chainDiagnosis{client: cfg, exitTargets: splitList(*diagnoseExit), exitSocks: *diagnoseSocks}
		if err := printJSON(os.Stdout, d.run(ctx)); err != nil {
			log.Fatal(err)
		}
		return
	}

	if *failoverFile != "" {
		if socks == nil {
			log.Fatal("[КЛИЕНТ] -failover-config работает только с -mode socks: в режиме VPN вход меняет приложение")
		}
		plan, err := loadFailoverPlan(*failoverFile, cfg)
		if err != nil {
			log.Fatalf("[КЛИЕНТ] -failover-config: %v", err)
		}
		if err := runFailover(ctx, plan, *listen, *socks, control); err != nil && ctx.Err() == nil {
			log.Fatalf("[КЛИЕНТ] %v", err)
		}
		log.Println("[КЛИЕНТ] Все воркеры завершены")
		return
	}

	if *peerAddr == "" || len(hashes) == 0 {
		log.Fatal("[КЛИЕНТ] Нужны -peer и -vk")
	}
	if *connPassword == "" {
		log.Fatal("[КЛИЕНТ] Нужен -password: WRAP ключ теперь выводится из пароля подключения")
	}

	if *pingOnly {
		os.Exit(runPing(ctx, cfg, os.Stdout))
	}

	log.Printf("[КЛИЕНТ] Слушаю: %s | Пир: %s", *listen, *peerAddr)
	log.Printf("[КЛИЕНТ] Режим: %s, TURN по TCP: %t, без DTLS: %t", activeConnMode, *turnTCP, *noDTLS || cfg.RawMode)
	log.Printf("[WRAP] Ключ выведен из пароля, режим RTP AEAD активен")

	err := runTunnel(ctx, cfg, *listen, control, appConfigHandler(*tunFdSock, socks))
	if err != nil && ctx.Err() == nil && !errors.Is(err, transport.ErrWorkersStopped) {
		log.Fatalf("[КЛИЕНТ] Ошибка запуска: %v", err)
	}
	log.Println("[КЛИЕНТ] Все воркеры завершены")
}

// coreAuthMode переводит флаги приложения в режим ядра, где старый анонимный
// путь — отдельный режим.
func coreAuthMode(auth, anonPath string) string {
	switch strings.ToLower(strings.TrimSpace(auth)) {
	case "teams":
		return "teams"
	case "anonymous":
		if strings.EqualFold(strings.TrimSpace(anonPath), "legacy") {
			return "legacy"
		}
		return "anonymous"
	default:
		return "account"
	}
}

// requestedWorkers округляет число потоков вниз до целых групп, как это
// показывает приложение; ядро округлило бы вверх.
func requestedWorkers(n int, authMode string) int {
	n = min(n, maxWorkers)
	if authMode == "account" {
		return n
	}
	return max(n, workersPerGroup) / workersPerGroup * workersPerGroup
}

func runPing(ctx context.Context, cfg transport.ClientConfig, out io.Writer) int {
	client, err := transport.NewClient(ctx, cfg)
	if err == nil {
		rtt, pingErr := client.Ping(ctx)
		if err = pingErr; err == nil {
			fmt.Fprintf(out, "PING_RESULT|%d\n", rtt.Milliseconds())
			return 0
		}
	}
	fmt.Fprintf(out, "PING_ERROR|All hashes failed. Last error: %s\n", oneLine(err.Error()))
	return 1
}

func oneLine(s string) string { return strings.Join(strings.Fields(s), " ") }

func splitList(raw string) []string {
	return strings.FieldsFunc(raw, func(r rune) bool { return r == ',' || r == ' ' })
}

func watchSignals(ctx context.Context, cancel context.CancelFunc) {
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		select {
		case s := <-sig:
			armShutdownWatchdog()
			cancel()
			log.Printf("[КЛИЕНТ] Сигнал %v, завершаю...", s)
		case <-ctx.Done():
			return
		}
		<-sig
		os.Exit(1)
	}()
}

// readAppCommands исполняет команды приложения из stdin.
func readAppCommands(in io.Reader, stop context.CancelFunc, bridge *appBridge, control *clientControl) {
	scanner := bufio.NewScanner(in)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "STOP" {
			armShutdownWatchdog()
			stop()
			return
		}
		command, payload, hasPayload := strings.Cut(line, "|")
		if !strings.Contains(line, "error:tunnel stopped") {
			// Параметры команд — токены и креды: в журнал идёт только имя.
			if hasPayload {
				log.Printf("[STDIN] %s|…", command)
			} else {
				log.Printf("[STDIN] %s", command)
			}
		}
		switch command {
		case "PAUSE":
			control.setPaused(true)
		case "RESUME":
			control.setPaused(false)
		case "SCREEN_OFF":
			// Экран выключен: реже keepalive, чтобы радио спало.
			control.setScreenOff(true)
		case "SCREEN_ON":
			control.setScreenOff(false)
		case "NETWORK_CHANGED":
			control.networkChanged()
		case "CAPTCHA_RESULT":
			bridge.captchaResult(payload)
		case "TURN_CREDS":
			bridge.turnCreds(payload)
		}
	}
}
