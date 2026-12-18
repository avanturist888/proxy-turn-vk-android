package main

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/cbeuw/connutil"
	"github.com/pion/dtls/v3"
	"github.com/pion/dtls/v3/pkg/crypto/selfsign"
	"github.com/pion/logging"
	"github.com/pion/transport/v4/stdnet"
	"github.com/pion/turn/v5"
)

const (
	workerSendBuf      = 128
	sessionReadTimeout = 30 * time.Minute // Increased from 60s to 30min
	readBufSize        = 1600
	socketBufSize      = 625 * 1024
	keepaliveByte      = 0xFF // keepalive marker (DTLS-level или прямой obfs-кадр)
	// keepaliveInterval и режим экрана — в liveness.go.
	// keepaliveMinSize/keepaliveMaxSize: keepalive-пакет теперь не
	// фиксированного размера (было 1 байт постоянно) — случайная длина
	// 25-44 байта имитирует "тишину" OPUS в реальном звонке; постоянный
	// размер через равные интервалы — легко узнаваемый паттерн для DPI.
	keepaliveMinSize = 25
	keepaliveMaxSize = 20 // диапазон добавки к keepaliveMinSize (rand.Intn(20))
)

// obfsDirectConn — net.Conn поверх TURN relay БЕЗ DTLS.
//
// RTP-obfs (ChaCha20-Poly1305/AES-GCM AEAD, obfs.go) уже даёт полноценное
// шифрование+аутентификацию каждого пакета. DTLS поверх него был чистым
// оверхедом: self-signed сертификат с InsecureSkipVerify не добавлял
// реальной защиты, зато удваивал AEAD-обработку на пакет и требовал
// отдельного хендшейка (см. handshakeSem) на каждую из 9 воркер-сессий.
// Используется только когда tp.NoDTLS=true И useWrap=true (иначе тут вообще
// нет шифрования — тогда обязателен DTLS, см. ветку ниже).
type obfsDirectConn struct {
	relay                    net.PacketConn
	peer                     net.Addr
	wrapKey                  []byte
	cfg                      *ObfsConfig
	writeState               *ObfsState
	replay                   replayWindow
	onFirstAuthenticatedRead func()
	firstReadOnce            sync.Once
}

func (c *obfsDirectConn) Read(b []byte) (int, error) {
	wire := make([]byte, len(b)+128) // RTP-заголовок(24) + AEAD tag + padding
	for {
		n, _, err := c.relay.ReadFrom(wire)
		if err != nil {
			return 0, err
		}
		if !obfsIsRTPPacket(wire[:n]) {
			continue
		}
		m, unwrapErr := obfsUnwrapPacket(c.wrapKey, wire[:n], b)
		if unwrapErr != nil {
			continue
		}
		if !c.replay.accept(c.wrapKey, wire[:n]) {
			continue
		}
		if c.onFirstAuthenticatedRead != nil {
			c.firstReadOnce.Do(c.onFirstAuthenticatedRead)
		}
		if obfsHasExtension(wire[:n]) {
			c.writeState.EnableExtension()
			if c.cfg.Unified && obfsPeerAcceptsDual(wire[:n]) && c.writeState.EnableDual(c.wrapKey, c.cfg.SSRC) {
				log.Printf("[ПРЯМОЙ] RTP: голос и видео идут отдельными потоками")
			}
		}
		return m, nil
	}
}

func (c *obfsDirectConn) Write(b []byte) (int, error) {
	wrapped, err := obfsWrapPacket(c.wrapKey, b, c.cfg, c.writeState)
	if err != nil {
		return 0, err
	}
	if _, err := c.relay.WriteTo(wrapped, c.peer); err != nil {
		return 0, err
	}
	return len(b), nil
}

func (c *obfsDirectConn) Close() error                       { return c.relay.Close() }
func (c *obfsDirectConn) LocalAddr() net.Addr                { return c.relay.LocalAddr() }
func (c *obfsDirectConn) RemoteAddr() net.Addr               { return c.peer }
func (c *obfsDirectConn) SetDeadline(t time.Time) error      { return c.relay.SetDeadline(t) }
func (c *obfsDirectConn) SetReadDeadline(t time.Time) error  { return c.relay.SetReadDeadline(t) }
func (c *obfsDirectConn) SetWriteDeadline(t time.Time) error { return c.relay.SetWriteDeadline(t) }

// handshakeSem ограничивает одновременные DTLS-рукопожатия. Было 3: на
// 18+ потоках рукопожатия шли тройками, а одно зависшее держало слот до
// таймаута. Рукопожатие — несколько пакетов через VK и одна ECDSA-подпись,
// так что 16 параллельно не нагружают даже слабый телефон.
var handshakeSem = make(chan struct{}, 16)

// dtlsHandshakeTimeout — сколько ждать рукопожатие. Через VK оно занимает
// доли секунды; если за 20 с (с экспоненциальным повтором полётов начиная
// с 0,5 с: 0,5 → 1 → 2 → 4 → 8 с) не прошло — дальше ждать бесполезно,
// лучше переподключить поток. Было 50 с.
const dtlsHandshakeTimeout = 20 * time.Second

// dtlsFlightInterval — как часто DTLS повторяет потерянный полёт
// (по умолчанию в pion 1 с).
const dtlsFlightInterval = 500 * time.Millisecond

// NullLoggerFactory подавляет логи pion
type NullLoggerFactory struct{}

func (n *NullLoggerFactory) NewLogger(_ string) logging.LeveledLogger { return &NullLogger{} }

type NullLogger struct{}

func (n *NullLogger) Trace(_ string)                    {}
func (n *NullLogger) Tracef(_ string, _ ...interface{}) {}
func (n *NullLogger) Debug(_ string)                    {}
func (n *NullLogger) Debugf(_ string, _ ...interface{}) {}
func (n *NullLogger) Info(_ string)                     {}
func (n *NullLogger) Infof(_ string, _ ...interface{})  {}
func (n *NullLogger) Warn(_ string)                     {}
func (n *NullLogger) Warnf(_ string, _ ...interface{})  {}
func (n *NullLogger) Error(_ string)                    {}
func (n *NullLogger) Errorf(_ string, _ ...interface{}) {}

// connectedUDPConn — обёртка для connected UDP socket → PacketConn
type connectedUDPConn struct{ *net.UDPConn }

func (c *connectedUDPConn) WriteTo(p []byte, _ net.Addr) (int, error) { return c.Write(p) }

// cancelBoundCloser ties an underlying socket closer to ctx cancellation so
// hung reads/writes unblock immediately when ctx is cancelled, while Close()
// unregisters the callback to avoid accumulating callbacks on long-lived ctx.
type cancelBoundCloser struct {
	closer io.Closer
	stop   func() bool
	once   sync.Once
	err    error
}

func wrapCancelCloser(ctx context.Context, c io.Closer) io.Closer {
	stop := context.AfterFunc(ctx, func() {
		_ = c.Close()
	})
	return &cancelBoundCloser{
		closer: c,
		stop:   stop,
	}
}

func (w *cancelBoundCloser) Close() error {
	w.once.Do(func() {
		w.stop()
		w.err = w.closer.Close()
	})
	return w.err
}

func resolveTURNUDPAddr(ctx context.Context, turnAddr string) (string, error) {
	host, port, err := net.SplitHostPort(turnAddr)
	if err != nil {
		return "", fmt.Errorf("резолв TURN: %w", err)
	}
	if ip := net.ParseIP(strings.Trim(host, "[]")); ip != nil {
		return net.JoinHostPort(ip.String(), port), nil
	}
	ips, err := net.DefaultResolver.LookupIPAddr(ctx, host)
	if err != nil {
		return "", fmt.Errorf("резолв TURN: %w", err)
	}
	for _, ipAddr := range ips {
		if v4 := ipAddr.IP.To4(); v4 != nil {
			return net.JoinHostPort(v4.String(), port), nil
		}
	}
	if len(ips) == 0 {
		return "", fmt.Errorf("резолв TURN: пустой ответ DNS для %s", host)
	}
	return net.JoinHostPort(ips[0].IP.String(), port), nil
}

// dialTURNUDP opens a protected UDP socket to turnAddr. Unlike TCP, the UDP
// socket is intentionally NOT closed by ctx cancellation via wrapCancelCloser
// so that relay.Close() can still send TURN Refresh(lifetime=0) on teardown
// before defer turnConnCloser.Close() releases the socket.
func dialTURNUDP(ctx context.Context, turnAddr string) (net.PacketConn, io.Closer, string, error) {
	if err := ctx.Err(); err != nil {
		return nil, nil, "", fmt.Errorf("подключение TURN UDP: %w", err)
	}
	resolvedAddr, err := resolveTURNUDPAddr(ctx, turnAddr)
	if err != nil {
		return nil, nil, "", err
	}
	conn, err := protectedDial(ctx, "udp", resolvedAddr)
	if err != nil {
		return nil, nil, "", fmt.Errorf("подключение TURN UDP: %w", err)
	}
	c, ok := conn.(*net.UDPConn)
	if !ok {
		_ = conn.Close()
		return nil, nil, "", fmt.Errorf("подключение TURN UDP: неожиданный тип соединения %T", conn)
	}
	_ = c.SetReadBuffer(socketBufSize)
	_ = c.SetWriteBuffer(socketBufSize)
	return &connectedUDPConn{c}, c, resolvedAddr, nil
}

// dialTURNConn открывает сокет до TURN-сервера и оборачивает его в
// net.PacketConn, которого ждёт turn.ClientConfig.Conn. По умолчанию — UDP.
// Если tcp=true, поднимает TCP-соединение через DialContext и оборачивает его
// через turn.NewSTUNConn; если TCP недоступен при живом ctx, автоматически
// откатывается на TURN UDP. Возвращает также уже разрешённый IP:port адрес,
// чтобы Pion не выполнял повторный блокирующий DNS-резолв без контекста.
func dialTURNConn(ctx context.Context, turnAddr string, tcp bool) (net.PacketConn, io.Closer, string, error) {
	if !tcp {
		return dialTURNUDP(ctx, turnAddr)
	}

	d := transportDialer(10 * time.Second)
	c, err := d.DialContext(ctx, "tcp", turnAddr)
	if err != nil {
		if ctx.Err() == nil {
			log.Printf("[TURN] TCP недоступен (%v), откат на UDP", err)
			return dialTURNUDP(ctx, turnAddr)
		}
		return nil, nil, "", fmt.Errorf("подключение TURN TCP: %w", err)
	}
	resolvedAddr := turnAddr
	if ra := c.RemoteAddr(); ra != nil && ra.String() != "" {
		resolvedAddr = ra.String()
	}
	return turn.NewSTUNConn(c), wrapCancelCloser(ctx, c), resolvedAddr, nil
}

func RunSession(
	ctx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	d *Dispatcher,
	localPort string,
	getConfig bool,
	configCh chan<- string,
	cfgCoord *configCoordinator,
	sessionID int,
	creds *Credentials,
	deviceID, password string,
	stats *Stats,
	allocateGate <-chan time.Time,
) (bool, error) {
	configDelivered := false
	var firstWrapUp uint32
	var firstWrapDown uint32
	var firstWireWrite uint32
	var firstWireRead uint32

	if len(creds.TurnURLs) == 0 {
		return false, fmt.Errorf("нет TURN URL в учетных данных")
	}
	selectedURL := creds.TurnURLs[sessionID%len(creds.TurnURLs)]

	urlhost, urlport, err := net.SplitHostPort(selectedURL)
	if err != nil {
		return false, fmt.Errorf("разбор TURN URL %q: %w", selectedURL, err)
	}
	if tp.Host != "" {
		urlhost = tp.Host
	}
	if tp.Port != "" {
		urlport = tp.Port
	}
	turnAddr := net.JoinHostPort(urlhost, urlport)

	turnConn, turnConnCloser, resolvedTurnAddr, err := dialTURNConn(ctx, turnAddr, tp.TCPTransport)
	if err != nil {
		return false, err
	}
	defer turnConnCloser.Close()

	if _, isUDP := turnConn.(*connectedUDPConn); !isUDP {
		log.Printf("[СЕССИЯ #%d] TURN TCP (%s)", sessionID, turnAddr)
	} else {
		log.Printf("[СЕССИЯ #%d] TURN UDP (%s)", sessionID, turnAddr)
	}

	// RequestedAddressFamily
	var addrFamily turn.RequestedAddressFamily
	if peer.IP.To4() != nil {
		addrFamily = turn.RequestedAddressFamilyIPv4
	} else {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}

	// Pion's default stdnet.NewNet enumerates network interfaces through
	// NETLINK_ROUTE. Some Huawei/Honor ROMs deny that operation to apps.
	// The zero-value stdnet.Net provides everything this UDP client uses
	// without performing the unnecessary interface enumeration.
	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         resolvedTurnAddr,
		TURNServerAddr:         resolvedTurnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               creds.User,
		Password:               creds.Pass,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return false, fmt.Errorf("TURN клиент: %w", err)
	}
	defer tc.Close()

	if err = tc.Listen(); err != nil {
		return false, fmt.Errorf("TURN Listen: %w", err)
	}

	// Глобальный rate-limit на сам момент TURN Allocate (не только на старт
	// горутины воркера, см. workerDelay в group.go) — не более одной новой
	// TURN-аллокации за тик по всей группе, независимо от того, сколько
	// воркеров сейчас готовы её сделать. Без этого стаггеринг старта не
	// спасает: на нестабильной сети (ретраи/задержки Allocate) несколько
	// воркеров всё равно накладываются друг на друга и вместе выжигают
	// VK-квоту (error 486) быстрее, чем должны. Тот же приём использует
	// free-turn-proxy (internal/proxy/udprelay/loop.go, общий 200ms-тикер).
	if allocateGate != nil {
		select {
		case <-allocateGate:
		case <-ctx.Done():
			return false, ctx.Err()
		}
	}

	stopAlloc := context.AfterFunc(ctx, func() {
		_ = turnConn.SetDeadline(time.Now())
		tc.Close()
	})
	relay, err := tc.Allocate()
	allocCancelUnregistered := stopAlloc()
	if err != nil {
		if isAuthError(err) {
			handleAuthError(creds.CacheStreamID, creds.User, creds.Pass)
		}
		if isTurnQuotaError(strings.ToLower(err.Error())) {
			return false, fmt.Errorf("TURN квота: %w", err)
		}
		return false, fmt.Errorf("TURN Allocate: %w", err)
	}
	defer func() {
		_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
		_ = relay.Close()
	}()
	if !allocCancelUnregistered || ctx.Err() != nil {
		return false, ctx.Err()
	}

	// Reset error count on successful allocation (only if cache still holds this snapshot).
	resetAuthErrorCount(creds.CacheStreamID, creds.User, creds.Pass)

	log.Printf("[СЕССИЯ #%d] Relay: %s", sessionID, relay.LocalAddr())

	sessCtx, sessCancel := context.WithCancel(ctx)
	defer sessCancel()

	// Keepalive goroutine (TURN binding request)
	var sessionWg sync.WaitGroup
	sessionWg.Add(1)
	go func() {
		defer sessionWg.Done()
		t := time.NewTicker(10 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-sessCtx.Done():
				return
			case <-t.C:
				tc.SendBindingRequest()
			}
		}
	}()

	useWrap := len(tp.WrapKey) == wrapKeyLen

	var activeConn net.Conn
	var relayWg sync.WaitGroup
	sessionErrCh := make(chan error, 1)
	recordSessionErr := func(err error) {
		if err == nil {
			return
		}
		select {
		case sessionErrCh <- err:
		default:
		}
	}
	takeRelayErr := func() error {
		if ctx.Err() != nil || sessCtx.Err() == nil {
			return nil
		}
		select {
		case relayErr := <-sessionErrCh:
			return relayErr
		default:
			return nil
		}
	}

	directMode := useWrap && (tp.NoDTLS || tp.RawMode)
	if directMode {
		// ─── Прямой режим: RTP-obfs AEAD прямо поверх TURN relay, без DTLS ───
		obfsCfg, obfsErr := NewObfsConfig(tp.ObfsMode)
		if obfsErr != nil {
			return false, fmt.Errorf("RTP-obfs config: %w", obfsErr)
		}
		obfsWriteState, obfsErr := NewObfsState()
		if obfsErr != nil {
			return false, fmt.Errorf("RTP-obfs state: %w", obfsErr)
		}
		obfsWriteState.OfferExtension()
		var onFirstAuthRead func()
		if getVkAuthMode() == vkAuthModeTeams {
			cacheID := getCacheID(creds.CacheStreamID)
			credUser, credPass := creds.User, creds.Pass
			onFirstAuthRead = func() {
				confirmTeamsStored(cacheID, credUser, credPass)
			}
		}
		activeConn = &obfsDirectConn{
			relay:                    relay,
			peer:                     peer,
			wrapKey:                  tp.WrapKey,
			cfg:                      obfsCfg,
			writeState:               obfsWriteState,
			onFirstAuthenticatedRead: onFirstAuthRead,
		}
		log.Printf("[ВОРКЕР #%d] [ПРЯМОЙ] Без DTLS, только RTP-obfs AEAD ✓", sessionID)
	} else {
		// ─── Классический режим: DTLS поверх RTP-obfs (обратная совместимость) ───
		pipeA, pipeB := connutil.AsyncPacketPipe()
		defer pipeA.Close()
		defer pipeB.Close()

		var dtlsObfsCfg *ObfsConfig
		var obfsWriteState *ObfsState
		if useWrap {
			dtlsObfsCfg, err = NewObfsConfig(tp.ObfsMode)
			if err != nil {
				return false, fmt.Errorf("RTP-obfs config: %w", err)
			}
			obfsWriteState, err = NewObfsState()
			if err != nil {
				return false, fmt.Errorf("RTP-obfs state: %w", err)
			}
			obfsWriteState.OfferExtension()
		}

		relayWg.Add(2)
		stopRelay := context.AfterFunc(sessCtx, func() {
			_ = relay.SetDeadline(time.Now())
			_ = pipeA.SetDeadline(time.Now())
			_ = pipeA.Close()
			_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
			_ = relay.Close()
		})
		defer stopRelay()

		// relay → pipeA (UNWRAP: strip RTP header + decrypt)
		go func() {
			defer relayWg.Done()
			defer sessCancel()
			// Max incoming: RTP header+ext (24) + AEAD tag (16) + padding (up to 60).
			readBufLen := readBufSize + 128
			buf := make([]byte, readBufLen)
			plain := make([]byte, readBufSize)
			var replay replayWindow
			for {
				n, _, readErr := relay.ReadFrom(buf)
				if readErr != nil {
					if sessCtx.Err() == nil {
						recordSessionErr(fmt.Errorf("relay read: %w", readErr))
					}
					return
				}
				payload := buf[:n]
				if useWrap {
					if !obfsIsRTPPacket(payload) {
						log.Printf("[СЕССИЯ #%d] OBFS unwrap: unexpected packet (n=%d)", sessionID, n)
						continue
					}
					m, wrapErr := obfsUnwrapPacket(tp.WrapKey, payload, plain)
					if wrapErr != nil {
						log.Printf("[СЕССИЯ #%d] OBFS unwrap: %v (n=%d)", sessionID, wrapErr, n)
						continue
					}
					if !replay.accept(tp.WrapKey, payload) {
						continue
					}
					if obfsWriteState != nil && obfsHasExtension(payload) {
						obfsWriteState.EnableExtension()
						if dtlsObfsCfg.Unified && obfsPeerAcceptsDual(payload) && obfsWriteState.EnableDual(tp.WrapKey, dtlsObfsCfg.SSRC) {
							log.Printf("[СЕССИЯ #%d] RTP: голос и видео идут отдельными потоками", sessionID)
						}
					}
					payload = plain[:m]
				}
				if atomic.CompareAndSwapUint32(&firstWrapUp, 0, 1) {
					log.Printf("[СЕССИЯ #%d] [ДЕБАГ] Успешно расшифрован/получен ПЕРВЫЙ пакет от TURN Relay (%d байт)", sessionID, len(payload))
				}
				if _, writeErr := pipeA.WriteTo(payload, peer); writeErr != nil {
					return
				}
			}
		}()

		// pipeA → relay (WRAP: add RTP header + encrypt)
		go func() {
			defer relayWg.Done()
			defer sessCancel()
			b := make([]byte, readBufSize)
			for {
				n, _, readErr := pipeA.ReadFrom(b)
				if readErr != nil {
					return
				}
				out := b[:n]
				if useWrap {
					if dtlsObfsCfg != nil && obfsWriteState != nil {
						wrapped, wrapErr := obfsWrapPacket(tp.WrapKey, out, dtlsObfsCfg, obfsWriteState)
						if wrapErr != nil {
							log.Printf("[СЕССИЯ #%d] OBFS wrap: %v", sessionID, wrapErr)
							return
						}
						out = wrapped
					}
				}
				if atomic.CompareAndSwapUint32(&firstWrapDown, 0, 1) {
					log.Printf("[СЕССИЯ #%d] [ДЕБАГ] Успешно зашифрован/отправлен ПЕРВЫЙ пакет на TURN Relay (%d байт)", sessionID, len(out))
				}
				if _, writeErr := relay.WriteTo(out, peer); writeErr != nil {
					if sessCtx.Err() == nil {
						recordSessionErr(fmt.Errorf("relay write: %w", writeErr))
					}
					return
				}
			}
		}()

		// DTLS с поддержкой Connection ID (без SNI)
		cert, err := selfsign.GenerateSelfSigned()
		if err != nil {
			return false, fmt.Errorf("генерация сертификата: %w", err)
		}

		// Acquire handshake semaphore
		select {
		case handshakeSem <- struct{}{}:
		case <-sessCtx.Done():
			if relayErr := takeRelayErr(); relayErr != nil {
				return false, relayErr
			}
			return false, sessCtx.Err()
		}

		dtlsCfg := &dtls.Config{
			Certificates:          []tls.Certificate{cert},
			InsecureSkipVerify:    true,
			ExtendedMasterSecret:  dtls.RequireExtendedMasterSecret,
			CipherSuites:          []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
			ConnectionIDGenerator: dtls.OnlySendCIDGenerator(),
			MTU:                   1100,
			FlightInterval:        dtlsFlightInterval,
			// No ServerName (SNI) — less detectable by DPI
		}

		dtlsConn, err := dtls.Client(pipeB, peer, dtlsCfg)
		if err != nil {
			<-handshakeSem
			return false, fmt.Errorf("DTLS клиент: %w", err)
		}

		hctx, hcancel := context.WithTimeout(sessCtx, dtlsHandshakeTimeout)
		log.Printf("[ВОРКЕР #%d] [DTLS] Рукопожатие (Handshake)...", sessionID)
		err = dtlsConn.HandshakeContext(hctx)
		hcancel()
		<-handshakeSem // RELEASE SEMAPHORE IMMEDIATELY AFTER HANDSHAKE

		if err != nil {
			dtlsConn.Close()
			if relayErr := takeRelayErr(); relayErr != nil {
				return false, relayErr
			}
			if useWrap {
				errStr := strings.ToLower(err.Error())
				if strings.Contains(errStr, "deadline") || strings.Contains(errStr, "timeout") {
					return false, fmt.Errorf("WRAP_AUTH_TIMEOUT: DTLS timeout, пароль/WRAP не подтверждён")
				}
			}
			return false, fmt.Errorf("DTLS хендшейк: %w", err)
		}
		log.Printf("[ВОРКЕР #%d] [DTLS] Соединение установлено ✓", sessionID)
		activeConn = dtlsConn
	}
	defer activeConn.Close()

	var sessionReady atomic.Bool
	stopConn := context.AfterFunc(sessCtx, func() {
		if tp.RawMode && sessionReady.Load() && ctx.Err() != nil {
			_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
			_ = activeConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
			_, _ = activeConn.Write([]byte("DISCONNECT_RAW:" + deviceID))
		}
		_ = activeConn.SetDeadline(time.Now())
		_ = activeConn.Close()
		_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
		_ = relay.Close()
	})
	defer stopConn()

	stats.ActiveConnections.Add(1)
	defer stats.ActiveConnections.Add(-1)

	var confErr error
	configDelivered, confErr = negotiateSessionConfig(
		sessCtx, activeConn, tp.RawMode, localPort, deviceID, password,
		getConfig, configCh, cfgCoord, sessionID,
	)
	if confErr != nil {
		if !strings.Contains(confErr.Error(), "FATAL_AUTH") {
			if relayErr := takeRelayErr(); relayErr != nil {
				return false, relayErr
			}
		}
		return false, confErr
	}

	log.Printf("[ВОРКЕР #%d] [READY] Туннель готов к работе ✓", sessionID)
	sessionReady.Store(true)
	if !directMode && getVkAuthMode() == vkAuthModeTeams {
		confirmTeamsStored(getCacheID(creds.CacheStreamID), creds.User, creds.Pass)
	}

	// Регистрация в диспетчере
	slot := &WorkerSlot{
		ID:     sessionID,
		SendCh: make(chan []byte, workerSendBuf),
		PrioCh: make(chan []byte, prioBuf),
	}
	d.Register(slot)
	var unregisterOnce sync.Once
	unregister := func() {
		unregisterOnce.Do(func() {
			d.Unregister(slot)
		})
	}
	defer unregister()

	// Proxy activeConn ↔ Dispatcher
	var proxyWg sync.WaitGroup
	proxyWg.Add(3) // +1 for keepalive goroutine

	// Keepalive: prevents TURN allocation timeout and idle disconnect.
	// Пакет не пишется напрямую в activeConn (это была бы вторая горутина,
	// конкурирующая за conn с основным Writer'ом ниже) — кладётся в
	// slot.PrioCh неблокирующе, тем же путём, что и мелкие ACK-пакеты, и
	// уходит через единственную writer-горутину.
	liveness := newSessionLiveness(time.Now())
	go func() {
		defer proxyWg.Done()
		t := time.NewTicker(livenessTick)
		defer t.Stop()

		didBytes := make([]byte, 16)
		copy(didBytes, deviceID)
		planner := newLivenessPlanner(liveness, time.Now())

		for {
			select {
			case <-sessCtx.Done():
				return
			case now := <-t.C:
				st := planner.step(now, lowPowerMode.Load())
				if st.dead {
					log.Printf("[ВОРКЕР #%d] Сервер %s молчит %d с, переподключаю поток", sessionID, peer, int(st.silent.Seconds()))
					unregister()
					select {
					case sessionErrCh <- fmt.Errorf("поток не отвечает %d с", int(st.silent.Seconds())):
					default:
					}
					sessCancel()
					return
				}
				if !st.sendKeepalive {
					continue
				}
				size := keepaliveMinSize + rand.Intn(keepaliveMaxSize)
				pkt := getPktBuf(size)
				pkt[0] = keepaliveByte
				copy(pkt[1:17], didBytes)
				for i := 17; i < size; i++ {
					pkt[i] = keepaliveByte
				}
				select {
				case slot.PrioCh <- pkt:
				default:
					putPktBuf(pkt)
				}
			}
		}
	}()

	// Writer: dispatcher → activeConn. PrioCh (мелкие пакеты/ACK) всегда
	// проверяется первым, минуя SendCh с обычными данными — иначе ACK может
	// простоять в очереди за большим chunk'ом данных.
	go func() {
		defer proxyWg.Done()
		defer sessCancel()
		defer func() {
			for {
				select {
				case p := <-slot.PrioCh:
					putPktBuf(p)
				default:
					goto drainSend
				}
			}
		drainSend:
			for {
				select {
				case p := <-slot.SendCh:
					putPktBuf(p)
				default:
					return
				}
			}
		}()
		for {
			var pkt []byte
			var ok bool
			select {
			case pkt, ok = <-slot.PrioCh:
			default:
				select {
				case <-sessCtx.Done():
					return
				case pkt, ok = <-slot.PrioCh:
				case pkt, ok = <-slot.SendCh:
				}
			}
			if !ok {
				return
			}
			if sessCtx.Err() != nil {
				putPktBuf(pkt)
				return
			}
			// 3с, не sessionReadTimeout (30 мин). Запись пишет в
			// UDP-сокет к TURN relay, а не читает долгоживущее соединение;
			// 30-минутный дедлайн означал, что зависшая запись (переполненный
			// сокет-буфер ОС, плохая сеть) держала бы Writer колом полчаса,
			// пока очередь SendCh/PrioCh этого воркера копится и/или дропается
			// диспетчером выше (см. readLoop в dispatcher.go).
			_ = activeConn.SetWriteDeadline(time.Now().Add(3 * time.Second))
			if atomic.CompareAndSwapUint32(&firstWireWrite, 0, 1) {
				log.Printf("[ВОРКЕР #%d] [ДЕБАГ] Отправлен ПЕРВЫЙ пакет в соединение (%d байт)", sessionID, len(pkt))
			}
			_, writeErr := activeConn.Write(pkt)
			putPktBuf(pkt)
			if writeErr != nil {
				if sessCtx.Err() != nil {
					return
				}
				log.Printf("[ВОРКЕР #%d] Ошибка Writer: %v", sessionID, writeErr)
				select {
				case sessionErrCh <- fmt.Errorf("transport writer: %w", writeErr):
				default:
				}
				return
			}
		}
	}()

	// Reader: activeConn → dispatcher
	go func() {
		defer proxyWg.Done()
		defer sessCancel()
		runSessionReader(sessCtx, activeConn, d.ReturnCh, sessionID, &firstWireRead, sessionErrCh, liveness)
	}()

	proxyWg.Wait()
	unregister()
	sessCancel()
	relayWg.Wait()
	sessionWg.Wait()
	log.Printf("[СЕССИЯ #%d] Завершена", sessionID)
	select {
	case sessionErr := <-sessionErrCh:
		return configDelivered, sessionErr
	default:
	}
	return configDelivered, nil
}

// negotiateSessionConfig координирует запрос конфига между всеми группами:
// если другой воркер уже запросил конфиг, текущий ждёт исхода в cfgCoord.acquire(ctx) —
// при успехе сразу шлёт AUTH, при ошибке/NOCONF сам запрашивает конфиг на уже
// готовом соединении без запуска новой сессии. Недоставленный GETCONF завершает
// попытку ошибкой, чтобы воркер не оставался в [READY] без конфига.
func negotiateSessionConfig(
	ctx context.Context,
	activeConn net.Conn,
	rawMode bool,
	localPort, deviceID, password string,
	getConfig bool,
	configCh chan<- string,
	cfgCoord *configCoordinator,
	sessionID int,
) (bool, error) {
	if getConfig && configCh != nil {
		shouldRequest := true
		if cfgCoord != nil {
			var err error
			shouldRequest, err = cfgCoord.acquire(ctx)
			if err != nil {
				return false, err
			}
		}
		if shouldRequest {
			delivered := false
			if cfgCoord != nil {
				defer func() { cfgCoord.finish(delivered) }()
			}
			if rawMode {
				ip, dnsCSV, mtu, confErr := RequestRawConfig(activeConn, deviceID, password)
				if confErr != nil {
					if strings.Contains(confErr.Error(), "FATAL_AUTH") {
						return false, confErr
					}
					log.Printf("[ВОРКЕР #%d] Ошибка RAW-конфига: %v", sessionID, confErr)
					return false, fmt.Errorf("RAW-конфиг не получен: %w", confErr)
				}
				if ip == "" {
					log.Printf("[ВОРКЕР #%d] Сервер ещё не назначил raw IP, повторим позже", sessionID)
					return false, fmt.Errorf("RAW-конфиг не получен (NOCONF)")
				}
				conf := fmt.Sprintf("RAWCONF:%s|%s|%d", ip, dnsCSV, mtu)
				select {
				case configCh <- conf:
					delivered = true
					log.Printf("[ВОРКЕР #%d] RAW-конфиг получен (ip=%s)", sessionID, ip)
				default:
					delivered = true
					log.Printf("[ВОРКЕР #%d] RAW-конфиг уже был доставлен другим воркером", sessionID)
				}
				return delivered, nil
			}

			conf, confErr := RequestConfig(activeConn, localPort, deviceID, password)
			if confErr != nil {
				if strings.Contains(confErr.Error(), "FATAL_AUTH") {
					return false, confErr
				}
				log.Printf("[ВОРКЕР #%d] Ошибка конфига: %v", sessionID, confErr)
				return false, fmt.Errorf("конфиг не получен: %w", confErr)
			}
			if conf == "" {
				log.Printf("[ВОРКЕР #%d] Сервер ещё не выдал WireGuard-конфиг, повторим позже", sessionID)
				return false, fmt.Errorf("конфиг не получен (NOCONF)")
			}
			select {
			case configCh <- conf:
				delivered = true
				log.Printf("[ВОРКЕР #%d] Конфиг получен", sessionID)
			default:
				delivered = true
				log.Printf("[ВОРКЕР #%d] Конфиг уже был доставлен другим воркером", sessionID)
			}
			return delivered, nil
		}
	}

	if authErr := SendAuth(activeConn, deviceID, password); authErr != nil {
		log.Printf("[ВОРКЕР #%d] Ошибка авторизации: %v", sessionID, authErr)
	}
	return false, nil
}

func runSessionReader(
	sessCtx context.Context,
	activeConn net.Conn,
	returnCh chan<- []byte,
	sessionID int,
	firstWireRead *uint32,
	sessionErrCh chan<- error,
	liveness *sessionLiveness,
) {
	b := make([]byte, 2000)
	for {
		if sessCtx.Err() != nil {
			return
		}
		_ = activeConn.SetReadDeadline(time.Now().Add(sessionReadTimeout))
		n, readErr := activeConn.Read(b)
		if readErr != nil {
			if sessCtx.Err() != nil {
				return
			}
			if ne, ok := readErr.(net.Error); ok && ne.Timeout() {
				continue
			}
			log.Printf("[ВОРКЕР #%d] Ошибка Reader: %v", sessionID, readErr)
			select {
			case sessionErrCh <- fmt.Errorf("transport reader: %w", readErr):
			default:
			}
			return
		}

		// Ответ сервера на keepalive — пульс для проверки живости.
		if n == 1 && b[0] == keepaliveByte {
			if liveness != nil {
				liveness.notePong(time.Now())
			}
			continue
		}
		if liveness != nil {
			liveness.noteRx(time.Now())
		}

		if firstWireRead != nil && atomic.CompareAndSwapUint32(firstWireRead, 0, 1) {
			log.Printf("[ВОРКЕР #%d] [ДЕБАГ] Получен ПЕРВЫЙ пакет из соединения (%d байт)", sessionID, n)
		}

		pkt := getPktBuf(n)
		copy(pkt, b[:n])
		select {
		case returnCh <- pkt:
		case <-sessCtx.Done():
			putPktBuf(pkt)
			return
		default:
			putPktBuf(pkt)
		}
	}
}

func RunPing(
	ctx context.Context,
	tp *TurnParams,
	peer *net.UDPAddr,
	creds *Credentials,
) (int64, error) {
	startPing := time.Now()

	if len(creds.TurnURLs) == 0 {
		return 0, fmt.Errorf("нет TURN URL")
	}
	selectedURL := creds.TurnURLs[0]

	urlhost, urlport, err := net.SplitHostPort(selectedURL)
	if err != nil {
		return 0, err
	}
	if tp.Host != "" {
		urlhost = tp.Host
	}
	if tp.Port != "" {
		urlport = tp.Port
	}
	turnAddr := net.JoinHostPort(urlhost, urlport)

	turnConn, turnConnCloser, resolvedTurnAddr, err := dialTURNConn(ctx, turnAddr, tp.TCPTransport)
	if err != nil {
		return 0, err
	}
	defer turnConnCloser.Close()

	var addrFamily turn.RequestedAddressFamily
	if peer.IP.To4() != nil {
		addrFamily = turn.RequestedAddressFamilyIPv4
	} else {
		addrFamily = turn.RequestedAddressFamilyIPv6
	}

	tc, err := turn.NewClient(&turn.ClientConfig{
		STUNServerAddr:         resolvedTurnAddr,
		TURNServerAddr:         resolvedTurnAddr,
		Conn:                   turnConn,
		Net:                    new(stdnet.Net),
		Username:               creds.User,
		Password:               creds.Pass,
		RequestedAddressFamily: addrFamily,
		LoggerFactory:          &NullLoggerFactory{},
	})
	if err != nil {
		return 0, err
	}
	defer tc.Close()

	if err = tc.Listen(); err != nil {
		return 0, err
	}

	stopAlloc := context.AfterFunc(ctx, func() {
		_ = turnConn.SetDeadline(time.Now())
		tc.Close()
	})
	relay, err := tc.Allocate()
	allocUnregistered := stopAlloc()
	if err != nil {
		return 0, err
	}
	defer func() {
		_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
		_ = relay.Close()
	}()
	if !allocUnregistered || ctx.Err() != nil {
		return 0, ctx.Err()
	}

	pipeA, pipeB := connutil.AsyncPacketPipe()
	defer pipeA.Close()
	defer pipeB.Close()

	sessCtx, sessCancel := context.WithCancel(ctx)
	defer sessCancel()

	stopPingRelay := context.AfterFunc(sessCtx, func() {
		_ = pipeA.SetDeadline(time.Now())
		_ = pipeA.Close()
		_ = turnConn.SetWriteDeadline(time.Now().Add(200 * time.Millisecond))
		_ = relay.Close()
	})
	defer stopPingRelay()

	var relayWg sync.WaitGroup
	relayWg.Add(2)

	useWrap := len(tp.WrapKey) == wrapKeyLen
	var obfsCfg *ObfsConfig
	var obfsWriteState *ObfsState
	if useWrap {
		obfsCfg, err = NewObfsConfig(tp.ObfsMode)
		if err != nil {
			return 0, fmt.Errorf("RTP-obfs config: %w", err)
		}
		obfsWriteState, err = NewObfsState()
		if err != nil {
			return 0, fmt.Errorf("RTP-obfs state: %w", err)
		}
	}

	// relay → pipeA
	go func() {
		defer relayWg.Done()
		defer sessCancel()
		buf := make([]byte, readBufSize+128)
		plain := make([]byte, readBufSize)
		var replay replayWindow
		for {
			n, _, err := relay.ReadFrom(buf)
			if err != nil {
				return
			}
			payload := buf[:n]
			if useWrap {
				if !obfsIsRTPPacket(payload) {
					continue
				}
				m, err := obfsUnwrapPacket(tp.WrapKey, payload, plain)
				if err != nil {
					continue
				}
				if !replay.accept(tp.WrapKey, payload) {
					continue
				}
				payload = plain[:m]
			}
			_, _ = pipeA.WriteTo(payload, peer)
		}
	}()

	// pipeA → relay
	go func() {
		defer relayWg.Done()
		defer sessCancel()
		b := make([]byte, readBufSize)
		for {
			n, _, err := pipeA.ReadFrom(b)
			if err != nil {
				return
			}
			out := b[:n]
			if useWrap {
				wrapped, err := obfsWrapPacket(tp.WrapKey, out, obfsCfg, obfsWriteState)
				if err != nil {
					return
				}
				out = wrapped
			}
			_, _ = relay.WriteTo(out, peer)
		}
	}()

	cert, err := selfsign.GenerateSelfSigned()
	if err != nil {
		return 0, err
	}

	dtlsCfg := &dtls.Config{
		Certificates:          []tls.Certificate{cert},
		InsecureSkipVerify:    true,
		ExtendedMasterSecret:  dtls.RequireExtendedMasterSecret,
		CipherSuites:          []dtls.CipherSuiteID{dtls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
		ConnectionIDGenerator: dtls.OnlySendCIDGenerator(),
		MTU:                   1100,
		FlightInterval:        dtlsFlightInterval,
	}

	dtlsConn, err := dtls.Client(pipeB, peer, dtlsCfg)
	if err != nil {
		return 0, err
	}
	defer dtlsConn.Close()

	hctx, hcancel := context.WithTimeout(sessCtx, 15*time.Second)
	defer hcancel()

	err = dtlsConn.HandshakeContext(hctx)
	if err != nil {
		return 0, err
	}

	rtt := time.Since(startPing).Milliseconds()
	// Handshake completes -> we have a successful round trip!
	return rtt, nil
}
