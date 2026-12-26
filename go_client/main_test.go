package main

import (
	"context"
	"errors"
	"log"
	"strings"
	"testing"
	"time"

	"wg-turn-client/wdttcore/transport"
)

func TestCoreAuthMode(t *testing.T) {
	for _, c := range []struct{ auth, path, want string }{
		{"anonymous", "vkcalls", "anonymous"},
		{" Anonymous ", "LEGACY", "legacy"},
		{"teams", "legacy", "teams"},
		{"account", "legacy", "account"},
		{"", "vkcalls", "account"}, // незнакомый режим — вход через аккаунт
	} {
		if got := coreAuthMode(c.auth, c.path); got != c.want {
			t.Errorf("coreAuthMode(%q, %q) = %q, want %q", c.auth, c.path, got, c.want)
		}
	}
}

// Число потоков должно совпадать с тем, что показывает приложение.
func TestRequestedWorkers(t *testing.T) {
	for _, c := range []struct {
		n    int
		mode string
		want int
	}{{1, "anonymous", 9}, {17, "teams", 9}, {27, "legacy", 27}, {500, "anonymous", 108}, {16, "account", 16}, {3, "account", 3}} {
		if got := requestedWorkers(c.n, c.mode); got != c.want {
			t.Errorf("requestedWorkers(%d, %s) = %d, want %d", c.n, c.mode, got, c.want)
		}
	}
}

// disarmShutdownWatchdog: сторож, оставшийся взведённым, завершил бы процесс
// посреди следующих тестов.
func disarmShutdownWatchdog() {
	shutdownWatchdogMu.Lock()
	defer shutdownWatchdogMu.Unlock()
	if shutdownWatchdogTimer != nil {
		shutdownWatchdogTimer.Stop()
		shutdownWatchdogTimer = nil
	}
}

func TestStdinCommandsReachNextClientAndHideSecrets(t *testing.T) {
	buf := captureLog(t)
	stopped := false
	control := &clientControl{}
	in := strings.NewReader("SCREEN_OFF\nPAUSE\nNETWORK_CHANGED\nCAPTCHA_RESULT|7|captcha-secret\n" +
		"TURN_CREDS|invite-secret|creds-secret\nSTOP\nSCREEN_ON\n")
	t.Cleanup(disarmShutdownWatchdog)
	readAppCommands(in, func() { stopped = true }, newAppBridge(make(lineSink, 1)), control)
	if !stopped || !control.screenOff || !control.paused {
		t.Fatalf("stopped=%t control=%+v", stopped, control)
	}
	if shutdownWatchdogTimer == nil {
		t.Fatal("STOP не взвёл сторож завершения")
	}
	if !strings.Contains(buf.String(), "[STDIN] SCREEN_OFF\n") {
		t.Fatalf("приложение ждёт строку [STDIN] SCREEN_OFF:\n%s", buf)
	}
	if strings.Contains(buf.String(), "secret") {
		t.Fatalf("параметры команд попали в журнал:\n%s", buf)
	}
}

func TestClassifyHashCheckError(t *testing.T) {
	for _, c := range []struct {
		err  error
		want string
	}{
		{&transport.AnonCallsDisabledError{Code: 960}, "auth"},
		{&transport.CallUnavailableError{Code: 951}, "dead"},
		{&transport.CallUnavailableError{Code: 9000}, "dead"},
		{errors.New("CAPTCHA_WAIT_REQUIRED"), "captcha"},
		{errors.New("VK request: rate limit"), "limited"},
		{errors.New("lookup failed"), "network"},
		{errors.New("other"), "error"},
	} {
		if got, _ := classifyHashCheckError(c.err); got != c.want {
			t.Errorf("%v: %q, want %q", c.err, got, c.want)
		}
	}
}

func TestWithDefaultMTU(t *testing.T) {
	if got := withDefaultMTU("[Interface]\nPrivateKey = x"); got != "[Interface]\nMTU = 1280\nPrivateKey = x" {
		t.Fatalf("%q", got)
	}
	if got := withDefaultMTU("[Interface]\nMTU = 1200"); got != "[Interface]\nMTU = 1200" {
		t.Fatalf("%q", got)
	}
}

type blockingWriter struct{ unblock chan struct{} }

func (b *blockingWriter) Write(p []byte) (int, error) {
	<-b.unblock
	return len(p), nil
}

func TestShutdownWatchdogDoesNotBlockOnFullLogPipe(t *testing.T) {
	origOut, origExit := log.Writer(), shutdownWatchdogExit
	unblock := make(chan struct{})
	log.SetOutput(&blockingWriter{unblock})
	exited := make(chan int, 1)
	shutdownWatchdogExit = func(code int) { exited <- code }
	t.Cleanup(func() {
		close(unblock)
		log.SetOutput(origOut)
		shutdownWatchdogExit = origExit
	})
	timer := armShutdownWatchdogWith(25*time.Millisecond, shutdownWatchdogOnExpire)
	defer timer.Stop()
	select {
	case code := <-exited:
		if code != 0 {
			t.Fatalf("код выхода %d", code)
		}
	case <-time.After(time.Second):
		t.Fatal("сторож завершения заблокирован журналом")
	}
}

// Отменённое подключение отдаёт управление и освобождает порт.
func TestEntryTunnelStopsOnCancel(t *testing.T) {
	captureLog(t)
	const link = "CancelInviteLink"
	transport.InjectTurnCreds(link, "u", "p", []string{"127.0.0.1:9"})
	listen := freeAddr(t, "udp")
	cfg := transport.ClientConfig{
		Peer: "127.0.0.1:9", Password: "secret", Hashes: []string{link}, VkAuthMode: "account", Workers: 1,
	}
	ctx, cancel := context.WithTimeout(context.Background(), 200*time.Millisecond)
	defer cancel()
	started := time.Now()
	if _, err := openEntryTunnel(ctx, cfg, listen, &clientControl{}); err == nil {
		t.Fatal("подключение без сервера удалось")
	}
	if took := time.Since(started); took > 5*time.Second {
		t.Fatalf("остановка заняла %v", took)
	}
	conn, err := listenUDP(listen)
	if err != nil {
		t.Fatalf("порт не освобождён: %v", err)
	}
	_ = conn.Close()
}
