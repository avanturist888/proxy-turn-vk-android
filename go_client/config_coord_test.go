package main

import (
	"context"
	"errors"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// Воркеры всех групп конкурируют за запрос: одновременно в полёте не больше
// одного запроса, и после доставки новых запросов нет.
func TestConfigCoordinatorConcurrentGroupsSingleInFlight(t *testing.T) {
	c := &configCoordinator{}
	const groups, workers, rounds = 4, 8, 25

	var inFlight, maxInFlight, attempts, deliveries atomic.Int32
	var wg sync.WaitGroup
	for g := 0; g < groups; g++ {
		for w := 0; w < workers; w++ {
			wg.Add(1)
			go func(g int) {
				defer wg.Done()
				for r := 0; r < rounds; r++ {
					ok, err := c.acquire(context.Background())
					if err != nil {
						t.Errorf("unexpected acquire error: %v", err)
						return
					}
					if !ok {
						return
					}
					n := inFlight.Add(1)
					for {
						m := maxInFlight.Load()
						if n <= m || maxInFlight.CompareAndSwap(m, n) {
							break
						}
					}
					// Первая группа всегда не доставляет; остальные доставляют с третьей попытки.
					a := attempts.Add(1)
					delivered := g != 0 && a >= 3
					if delivered {
						deliveries.Add(1)
					}
					inFlight.Add(-1)
					c.finish(delivered)
				}
			}(g)
		}
	}
	wg.Wait()

	if got := maxInFlight.Load(); got != 1 {
		t.Fatalf("max concurrent config requests = %d, want 1", got)
	}
	if got := deliveries.Load(); got != 1 {
		t.Fatalf("config deliveries = %d, want exactly 1", got)
	}
	ok, err := c.acquire(context.Background())
	if err != nil || ok {
		t.Fatalf("after delivery acquire = (%v, %v), want (false, nil)", ok, err)
	}
}

// Ожидание в acquire уважает отмену контекста и не блокирует горутину.
func TestConfigCoordinatorAcquireRespectsContextCancel(t *testing.T) {
	c := &configCoordinator{}
	ok, err := c.acquire(context.Background())
	if !ok || err != nil {
		t.Fatalf("initial acquire = (%v, %v), want (true, nil)", ok, err)
	}
	defer c.finish(false)

	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	ok, err = c.acquire(ctx)
	if ok || !errors.Is(err, context.Canceled) {
		t.Fatalf("cancelled acquire = (%v, %v), want (false, context.Canceled)", ok, err)
	}
}

// runFakeConfigPeer читает один пакет от клиента и отправляет reply (если задан).
func runFakeConfigPeer(t *testing.T, reply string) (net.Conn, <-chan string) {
	t.Helper()
	client, server := net.Pipe()
	gotCh := make(chan string, 1)
	go func() {
		defer server.Close()
		buf := make([]byte, 512)
		n, err := server.Read(buf)
		if err != nil {
			gotCh <- ""
			return
		}
		gotCh <- string(buf[:n])
		if reply != "" {
			_, _ = server.Write([]byte(reply))
		}
	}()
	return client, gotCh
}

// Дедлайн ожидания ответа GETCONF/GETCONF_RAW обязан быть строго меньше
// серверного дедлайна первого пакета (30 с), чтобы ожидающий воркер успевал
// перехватить слот на своей исходной сессии.
func TestConfigRequestTimeoutBelowServerFirstPacketDeadline(t *testing.T) {
	const serverFirstPacketDeadline = 30 * time.Second
	if configRequestTimeout <= 0 || configRequestTimeout >= serverFirstPacketDeadline/2 {
		t.Fatalf("configRequestTimeout = %v, want (0, %v)", configRequestTimeout, serverFirstPacketDeadline/2)
	}
}

// Регрессия P1: воркер A отправил GETCONF/GETCONF_RAW, а ответ потерян (сервер A
// молчит до таймаута клиента). Пока A ждёт ответ, воркер B уже подключён и его
// сервер закрывает молчащее соединение по дедлайну первого пакета. Клиентский
// таймаут A должен сработать раньше дедлайна сервера B, чтобы B доставил конфиг
// по своей исходной сессии — без запуска третьей сессии.
func TestNegotiateSessionConfigWaitingPeerTakesOverAfterLostReplyBeforeServerDeadline(t *testing.T) {
	origTimeout := configRequestTimeout
	configRequestTimeout = 80 * time.Millisecond
	t.Cleanup(func() { configRequestTimeout = origTimeout })
	const serverFirstPacketDeadline = 400 * time.Millisecond

	for _, rawMode := range []bool{false, true} {
		name := "wireguard"
		replyB := "[Interface]\nPrivateKey=test\n"
		wantReq := "GETCONF:51820|dev1|pass1"
		wantConf := replyB
		if rawMode {
			name = "raw"
			replyB = "RAWCONF:10.66.0.2|1.1.1.1|1280"
			wantReq = "GETCONF_RAW:dev1|pass1"
			wantConf = replyB
		}

		t.Run(name, func(t *testing.T) {
			coord := &configCoordinator{}
			configCh := make(chan string, 1)

			// Сервер A читает запрос и молчит до конца теста (имитация потерянного ответа).
			cA, sA := net.Pipe()
			defer cA.Close()
			defer sA.Close()
			gotA := make(chan string, 1)
			go func() {
				buf := make([]byte, 512)
				n, _ := sA.Read(buf)
				gotA <- string(buf[:n])
			}()

			errACh := make(chan error, 1)
			go func() {
				delivered, err := negotiateSessionConfig(
					context.Background(), cA, rawMode, "51820", "dev1", "pass1",
					true, configCh, coord, 1,
				)
				if delivered {
					errACh <- errors.New("worker A unexpectedly delivered config")
					return
				}
				errACh <- err
			}()

			// Ждём, пока A точно отправил GETCONF и удерживает слот.
			if got := <-gotA; got != wantReq {
				t.Fatalf("worker A sent %q, want %q", got, wantReq)
			}

			// Сервер B ставит реальный дедлайн первого пакета (как handleConn/handleConnRaw)
			// и закрывает молчащее соединение по его истечении.
			cB, sB := net.Pipe()
			defer cB.Close()
			reqB := make(chan string, 1)
			serverBErr := make(chan error, 1)
			go func() {
				defer sB.Close()
				if err := sB.SetReadDeadline(time.Now().Add(serverFirstPacketDeadline)); err != nil {
					serverBErr <- err
					return
				}
				buf := make([]byte, 512)
				n, err := sB.Read(buf)
				if err != nil {
					serverBErr <- err
					return
				}
				reqB <- string(buf[:n])
				_ = sB.SetReadDeadline(time.Time{})
				_, err = sB.Write([]byte(replyB))
				serverBErr <- err
			}()

			// Запускаем B, пока A всё ещё ждёт потерянный ответ.
			type resB struct {
				delivered bool
				err       error
			}
			resBCh := make(chan resB, 1)
			go func() {
				d, err := negotiateSessionConfig(
					context.Background(), cB, rawMode, "51820", "dev1", "pass1",
					true, configCh, coord, 9,
				)
				resBCh <- resB{delivered: d, err: err}
			}()

			// A должен выйти по таймауту чтения, не дожидаясь закрытия sA.
			select {
			case errA := <-errACh:
				if errA == nil {
					t.Fatal("worker A must return timeout error on lost reply")
				}
			case <-time.After(2 * time.Second):
				t.Fatal("worker A did not time out on lost reply")
			}

			// B должен успеть перехватить слот и доставить конфиг до дедлайна сервера B.
			select {
			case rb := <-resBCh:
				if rb.err != nil || !rb.delivered {
					t.Fatalf("worker B delivered=%v err=%v, want true/nil", rb.delivered, rb.err)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("worker B did not take over config delivery after A timed out")
			}

			if errSB := <-serverBErr; errSB != nil {
				t.Fatalf("server B closed or failed before receiving config request: %v", errSB)
			}
			if got := <-reqB; got != wantReq {
				t.Fatalf("worker B sent %q, want %q", got, wantReq)
			}
			select {
			case conf := <-configCh:
				if conf != wantConf {
					t.Fatalf("delivered config = %q, want %q", conf, wantConf)
				}
			default:
				t.Fatal("config was not delivered to configCh")
			}
		})
	}
}

// После доставки конфига ожидающие и последующие воркеры шлют AUTH,
// а !getConfig и FATAL_AUTH соблюдают свои контракты.
func TestNegotiateSessionConfigAuthAfterDeliveryFatalAndDisabled(t *testing.T) {
	coord := &configCoordinator{}
	configCh := make(chan string, 1)

	// 1. !getConfig шлёт AUTH и не занимает слот.
	cDisabled, reqDisabled := runFakeConfigPeer(t, "")
	defer cDisabled.Close()
	delivered, err := negotiateSessionConfig(
		context.Background(), cDisabled, false, "51820", "dev1", "pass1",
		false, configCh, coord, 2,
	)
	if err != nil || delivered {
		t.Fatalf("disabled getConfig delivered=%v err=%v, want false/nil", delivered, err)
	}
	if got := <-reqDisabled; got != "AUTH:dev1|pass1" {
		t.Fatalf("disabled worker sent %q, want AUTH:dev1|pass1", got)
	}

	// 2. NOCONF возвращает ошибку и освобождает слот.
	cNoConf, reqNoConf := runFakeConfigPeer(t, "NOCONF")
	defer cNoConf.Close()
	delivered, err = negotiateSessionConfig(
		context.Background(), cNoConf, false, "51820", "dev1", "pass1",
		true, configCh, coord, 3,
	)
	if err == nil || delivered {
		t.Fatalf("NOCONF delivered=%v err=%v, want false/non-nil", delivered, err)
	}
	<-reqNoConf

	// 3. DENIED -> FATAL_AUTH и слот свободен.
	cFatal, reqFatal := runFakeConfigPeer(t, "DENIED:wrong_password")
	defer cFatal.Close()
	delivered, err = negotiateSessionConfig(
		context.Background(), cFatal, false, "51820", "dev1", "bad",
		true, configCh, coord, 4,
	)
	if err == nil || !strings.Contains(err.Error(), "FATAL_AUTH") || delivered {
		t.Fatalf("fatal auth delivered=%v err=%v, want false/FATAL_AUTH", delivered, err)
	}
	<-reqFatal

	// 4. Успешная доставка, затем следующий воркер шлёт AUTH.
	cOk, reqOk := runFakeConfigPeer(t, "[Interface]\nPrivateKey=ok\n")
	defer cOk.Close()
	delivered, err = negotiateSessionConfig(
		context.Background(), cOk, false, "51820", "dev1", "pass1",
		true, configCh, coord, 5,
	)
	if err != nil || !delivered {
		t.Fatalf("ok worker delivered=%v err=%v, want true/nil", delivered, err)
	}
	<-reqOk
	if got := <-configCh; !strings.Contains(got, "PrivateKey=ok") {
		t.Fatalf("unexpected config %q", got)
	}

	cAuth, reqAuth := runFakeConfigPeer(t, "")
	defer cAuth.Close()
	delivered, err = negotiateSessionConfig(
		context.Background(), cAuth, false, "51820", "dev1", "pass1",
		true, configCh, coord, 6,
	)
	if err != nil || delivered {
		t.Fatalf("post-delivery worker delivered=%v err=%v, want false/nil", delivered, err)
	}
	if got := <-reqAuth; got != "AUTH:dev1|pass1" {
		t.Fatalf("post-delivery worker sent %q, want AUTH:dev1|pass1", got)
	}
}
