package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"wg-turn-client/wdttcore/transport"
)

// lineSink — stdout клиента глазами приложения.
type lineSink chan string

func (s lineSink) Write(p []byte) (int, error) {
	s <- strings.TrimSpace(string(p))
	return len(p), nil
}

func captureLog(t *testing.T) *bytes.Buffer {
	t.Helper()
	var buf bytes.Buffer
	prev := log.Writer()
	log.SetOutput(&buf)
	t.Cleanup(func() { log.SetOutput(prev) })
	return &buf
}

func TestCaptchaBridgeMatchesRequestID(t *testing.T) {
	out := make(lineSink, 4)
	b := newAppBridge(out)
	req := transport.CaptchaRequest{Mode: "auto", RedirectURI: "https://captcha.example/?a=1", SessionToken: "sess|tok"}
	type result struct {
		token string
		err   error
	}
	ask := func(timeout time.Duration) chan result {
		ch := make(chan result, 1)
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), timeout)
			defer cancel()
			token, err := b.solveCaptcha(ctx, req)
			ch <- result{token, err}
		}()
		return ch
	}

	ch := ask(5 * time.Second)
	if line := <-out; line != "CAPTCHA_SOLVE|1|auto|https://captcha.example/?a=1|sess|tok" {
		t.Fatalf("строка запроса: %q", line)
	}
	b.captchaResult("0|stale")
	b.captchaResult("token-without-id")
	b.captchaResult("1|fresh|with|pipes")
	if r := <-ch; r.err != nil || r.token != "fresh|with|pipes" {
		t.Fatalf("ответ: %+v", r)
	}

	ch = ask(30 * time.Millisecond)
	<-out
	b.captchaResult("1|late") // ответ на прошлую капчу
	if r := <-ch; !errors.Is(r.err, context.DeadlineExceeded) {
		t.Fatalf("устаревший ответ принят: %+v", r)
	}
}

func TestCaptchaBridgeErrors(t *testing.T) {
	out := make(lineSink, 4)
	b := newAppBridge(out)
	for payload, check := range map[string]func(error) bool{
		"error:timeout":                 func(err error) bool { return errors.Is(err, context.DeadlineExceeded) },
		"error:timeout;non_interactive": func(err error) bool { return strings.Contains(err.Error(), "non_interactive") },
		"error:cancelled":               func(err error) bool { return strings.Contains(err.Error(), "cancelled") },
	} {
		errCh := make(chan error, 1)
		go func() {
			_, err := b.solveCaptcha(context.Background(), transport.CaptchaRequest{Mode: "manual"})
			errCh <- err
		}()
		id := strings.Split(<-out, "|")[1]
		b.captchaResult(id + "|" + payload)
		if err := <-errCh; err == nil || !check(err) {
			t.Errorf("%s: %v", payload, err)
		}
	}
	if _, err := b.solveCaptcha(inBackground(context.Background()), transport.CaptchaRequest{}); err == nil || len(out) != 0 {
		t.Fatalf("фоновая проверка открыла окно капчи: %v", err)
	}
}

func encodeCreds(t *testing.T, p turnCredsPayload) string {
	t.Helper()
	raw, err := json.Marshal(p)
	if err != nil {
		t.Fatal(err)
	}
	return base64.StdEncoding.EncodeToString(raw)
}

func TestAccountCredsBridge(t *testing.T) {
	const link = "AccountBridgeInviteLink"
	buf := captureLog(t)
	out := make(lineSink, 4)
	b := newAppBridge(out)
	type result struct {
		user string
		err  error
	}
	ask := func() chan result {
		ch := make(chan result, 1)
		go func() {
			user, _, _, err := b.accountCreds(context.Background(), link)
			ch <- result{user, err}
		}()
		if line := <-out; line != "VK_AUTH_REQUIRED|"+link {
			t.Fatalf("строка запроса: %q", line)
		}
		return ch
	}
	good := encodeCreds(t, turnCredsPayload{User: "tu", Pass: "tp-secret", URLs: []string{"turn:192.0.2.1:3478?transport=udp"}})

	ch := ask()
	b.turnCreds("another-link|" + good) // чужая ссылка не должна достаться этому запросу
	b.turnCreds(link + "|" + encodeCreds(t, turnCredsPayload{User: "tu"}))
	b.turnCreds(link + "|%%%")
	select {
	case r := <-ch:
		t.Fatalf("принят чужой или неполный ответ: %+v", r)
	case <-time.After(30 * time.Millisecond):
	}
	b.turnCreds(link + "|" + good)
	if r := <-ch; r.err != nil || r.user != "tu" {
		t.Fatalf("ответ: %+v", r)
	}

	ch = ask()
	b.turnCreds("error:cancelled")
	if r := <-ch; !errors.Is(r.err, transport.ErrVkAccountAuthCancelled) {
		t.Fatalf("отказ: %+v", r)
	}
	for _, leak := range []string{link, "tp-secret", good} {
		if strings.Contains(buf.String(), leak) {
			t.Fatalf("в журнал попало %q:\n%s", leak, buf)
		}
	}
}

func TestAnonDisabledAnnouncedOnce(t *testing.T) {
	var out bytes.Buffer
	b := newAppBridge(&out)
	for range 3 {
		b.onEvent(transport.Event{Name: "vk_anon_disabled"})
		b.onEvent(transport.Event{Name: "vk_start"})
	}
	if out.String() != "VK_ANON_DISABLED|\n" {
		t.Fatalf("stdout: %q", out.String())
	}
}

func TestVkCredsFileFeedsAccountMode(t *testing.T) {
	const link = "CredsFileInviteLink"
	path := filepath.Join(t.TempDir(), "creds.json")
	raw, _ := json.Marshal(map[string]any{"hashes": map[string]turnCredsPayload{
		"https://vk.com/call/join/" + link: {User: "u", Pass: "p", URLs: []string{"turn:192.0.2.1:3478"}},
	}})
	if err := os.WriteFile(path, raw, 0600); err != nil {
		t.Fatal(err)
	}
	if err := loadVkCredsFile(path); err != nil {
		t.Fatal(err)
	}
	user, _, urls, err := transport.GetCreds(context.Background(), link, 8100, "account")
	if err != nil || user != "u" || len(urls) != 1 || urls[0] != "192.0.2.1:3478" {
		t.Fatalf("user=%q urls=%v err=%v", user, urls, err)
	}
}

func TestTeamsCacheUsesRequestedFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "teams_ping_creds.json")
	s := appTokenStore{teamsFile: path}
	if err := s.Save(transport.TokenTeamsCreds, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if raw, err := os.ReadFile(path); err != nil || string(raw) != "{}" {
		t.Fatalf("файл: %q, %v", raw, err)
	}
	none := appTokenStore{}
	if err := none.Save(transport.TokenTeamsCreds, []byte("{}")); err != nil {
		t.Fatal(err)
	}
	if _, err := none.Load(transport.TokenTeamsCreds); err == nil {
		t.Fatal("без -teams-cache кэш не должен читаться с диска")
	}
}
