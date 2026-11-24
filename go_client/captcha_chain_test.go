package main

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestParseCaptchaV2PageFormatErrorRecognized(t *testing.T) {
	_, err := parseCaptchaV2Page("<html><body>no init block</body></html>")
	if err == nil {
		t.Fatal("expected parse error")
	}
	if !isCaptchaV2PageFormatError(err) {
		t.Fatalf("expected page format error, got %v", err)
	}
	if !errors.Is(err, errCaptchaV2InitJSONNotFound) {
		t.Fatalf("expected errCaptchaV2InitJSONNotFound, got %v", err)
	}
}

func TestRunCaptchaV2AttemptsStopsImmediatelyOnPageFormatError(t *testing.T) {
	calls := 0
	_, err := runCaptchaV2Attempts(context.Background(), 2, func(attempt int) (string, error) {
		calls++
		return "", errCaptchaV2InitJSONNotFound
	})
	if calls != 1 {
		t.Fatalf("attempts executed = %d, want 1", calls)
	}
	if !isCaptchaV2PageFormatError(err) {
		t.Fatalf("unexpected error: %v", err)
	}
}

func TestRunAutoCaptchaChainSkipsFinalGoV2OnPageFormatErrorAndUsesSingle12sWBV(t *testing.T) {
	var goV2Calls []int
	type wbvCall struct {
		mode    string
		timeout time.Duration
	}
	var wbvCalls []wbvCall

	token, err := runAutoCaptchaChain(
		context.Background(),
		1,
		func(maxAttempts int) (string, error) {
			goV2Calls = append(goV2Calls, maxAttempts)
			return "", errCaptchaV2InitJSONNotFound
		},
		func(mode string, timeout time.Duration) (string, error) {
			wbvCalls = append(wbvCalls, wbvCall{mode: mode, timeout: timeout})
			if mode == "manual" {
				return "manual-token", nil
			}
			return "", errors.New("webview captcha failed: error:captcha_element_not_found")
		},
	)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if token != "manual-token" {
		t.Fatalf("token = %q, want manual-token", token)
	}
	if len(goV2Calls) != 1 || goV2Calls[0] != 2 {
		t.Fatalf("goV2Calls = %v, want [2] (final Go v2 must be skipped)", goV2Calls)
	}
	if len(wbvCalls) != 2 {
		t.Fatalf("wbvCalls = %+v, want 2 calls (1 auto + 1 manual)", wbvCalls)
	}
	if wbvCalls[0].mode != "auto" || wbvCalls[0].timeout != 12*time.Second {
		t.Fatalf("first WBV call = %+v, want auto with 12s timeout", wbvCalls[0])
	}
	if wbvCalls[1].mode != "manual" {
		t.Fatalf("second WBV call = %+v, want manual", wbvCalls[1])
	}
}

func TestRunAutoCaptchaChainSkipsManualOnExplicitConnectionAttemptError(t *testing.T) {
	var goV2Calls []int
	var wbvModes []string

	_, err := runAutoCaptchaChain(
		context.Background(),
		1,
		func(maxAttempts int) (string, error) {
			goV2Calls = append(goV2Calls, maxAttempts)
			return "", errCaptchaV2InitJSONNotFound
		},
		func(mode string, timeout time.Duration) (string, error) {
			wbvModes = append(wbvModes, mode)
			return "", fmt.Errorf("webview captcha failed: error:CAPTCHA needs an explicit connection attempt")
		},
	)
	if err == nil {
		t.Fatal("expected error when explicit connection attempt is required")
	}
	if !isExplicitConnectionCaptchaError(err) {
		t.Fatalf("expected explicit connection error, got %v", err)
	}
	if len(goV2Calls) != 1 {
		t.Fatalf("goV2Calls = %v, want [2]", goV2Calls)
	}
	if len(wbvModes) != 1 || wbvModes[0] != "auto" {
		t.Fatalf("wbvModes = %v, want [auto] (manual must be skipped)", wbvModes)
	}
}

func TestRunAutoCaptchaChainRunsFinalGoV2OnNonFormatError(t *testing.T) {
	var goV2Calls []int
	var wbvModes []string

	token, err := runAutoCaptchaChain(
		context.Background(),
		1,
		func(maxAttempts int) (string, error) {
			goV2Calls = append(goV2Calls, maxAttempts)
			if len(goV2Calls) == 2 {
				return "final-go-token", nil
			}
			return "", errors.New("v2 captcha attempts exhausted (2)")
		},
		func(mode string, timeout time.Duration) (string, error) {
			wbvModes = append(wbvModes, mode)
			if timeout != 12*time.Second {
				t.Fatalf("auto timeout = %v, want 12s", timeout)
			}
			return "", errors.New("webview captcha timed out")
		},
	)
	if err != nil {
		t.Fatalf("unexpected error: %v", err)
	}
	if token != "final-go-token" {
		t.Fatalf("token = %q, want final-go-token", token)
	}
	if len(goV2Calls) != 2 || goV2Calls[0] != 2 || goV2Calls[1] != 1 {
		t.Fatalf("goV2Calls = %v, want [2 1]", goV2Calls)
	}
	if len(wbvModes) != 1 || wbvModes[0] != "auto" {
		t.Fatalf("wbvModes = %v, want [auto]", wbvModes)
	}
}

func TestRequestWebViewCaptchaIgnoresStaleRequestIDAndSupportsLegacy(t *testing.T) {
	origWriter := captchaRequestWriter
	t.Cleanup(func() {
		captchaRequestWriter = origWriter
		drainCaptchaResult()
	})

	emitted := make(chan string, 4)
	captchaRequestWriter = func(line string) {
		emitted <- line
	}

	captchaErr := &VkCaptchaError{
		RedirectURI:  "https://id.vk.ru/not_robot_captcha?test=1",
		SessionToken: "sess-tok",
	}

	// Case 1: stale response from an older reqID is discarded, matching reqID is accepted.
	type res struct {
		token string
		err   error
	}
	resCh := make(chan res, 1)
	go func() {
		tok, err := requestWebViewCaptcha(context.Background(), 1, captchaErr, "auto", time.Second)
		resCh <- res{token: tok, err: err}
	}()

	line := <-emitted
	parts := strings.Split(strings.TrimSpace(line), "|")
	if len(parts) != 5 || parts[0] != "CAPTCHA_SOLVE" || parts[2] != "auto" {
		t.Fatalf("unexpected CAPTCHA_SOLVE line: %q", line)
	}
	reqID := parts[1]

	// Deliver stale response with a mismatched reqID first, then the current reqID.
	enqueueCaptchaResult(parseCaptchaResultPayload("0|stale-token"))
	enqueueCaptchaResult(parseCaptchaResultPayload(reqID + "|fresh-token"))

	got := <-resCh
	if got.err != nil {
		t.Fatalf("unexpected error: %v", got.err)
	}
	if got.token != "fresh-token" {
		t.Fatalf("token = %q, want fresh-token", got.token)
	}

	// Case 2: only a stale response arrives -> must time out rather than accept stale token.
	resCh2 := make(chan res, 1)
	go func() {
		tok, err := requestWebViewCaptcha(context.Background(), 1, captchaErr, "auto", 60*time.Millisecond)
		resCh2 <- res{token: tok, err: err}
	}()
	<-emitted
	enqueueCaptchaResult(parseCaptchaResultPayload("999999|wrong-token"))

	got2 := <-resCh2
	if !isWebViewCaptchaTimeout(got2.err) {
		t.Fatalf("expected timeout when only stale response arrives, got token=%q err=%v", got2.token, got2.err)
	}

	// Case 3: response without reqID must be rejected (strict reqID matching).
	resCh3 := make(chan res, 1)
	go func() {
		tok, err := requestWebViewCaptcha(context.Background(), 1, captchaErr, "auto", 60*time.Millisecond)
		resCh3 <- res{token: tok, err: err}
	}()
	<-emitted
	enqueueCaptchaResult(parseCaptchaResultPayload("legacy-token"))

	got3 := <-resCh3
	if !isWebViewCaptchaTimeout(got3.err) {
		t.Fatalf("expected timeout when response lacks reqID, got token=%q err=%v", got3.token, got3.err)
	}
}

func TestRunAutoCaptchaChainSkipsManualOnNonInteractiveAutoFailure(t *testing.T) {
	// Subcase A: non-interactive auto timeout on non-format Go v2 error still runs final Go v2,
	// then skips manual WBV when final Go v2 also fails.
	var goV2Calls []int
	var wbvModes []string
	_, err := runAutoCaptchaChain(
		context.Background(),
		1,
		func(maxAttempts int) (string, error) {
			goV2Calls = append(goV2Calls, maxAttempts)
			return "", errors.New("v2 captcha attempts exhausted")
		},
		func(mode string, timeout time.Duration) (string, error) {
			wbvModes = append(wbvModes, mode)
			return "", fmt.Errorf("webview captcha timed out (non_interactive)")
		},
	)
	if err == nil {
		t.Fatal("expected error when non-interactive chain fails")
	}
	if len(goV2Calls) != 2 || goV2Calls[0] != 2 || goV2Calls[1] != 1 {
		t.Fatalf("goV2Calls = %v, want [2 1]", goV2Calls)
	}
	if len(wbvModes) != 1 || wbvModes[0] != "auto" {
		t.Fatalf("wbvModes = %v, want [auto] (manual must be skipped in non-interactive mode)", wbvModes)
	}

	// Subcase B: non-interactive auto slider error after page format error skips both final Go v2 and manual WBV.
	wbvModes = nil
	goV2Calls = nil
	_, err = runAutoCaptchaChain(
		context.Background(),
		1,
		func(maxAttempts int) (string, error) {
			goV2Calls = append(goV2Calls, maxAttempts)
			return "", errCaptchaV2InitJSONNotFound
		},
		func(mode string, timeout time.Duration) (string, error) {
			wbvModes = append(wbvModes, mode)
			return "", fmt.Errorf("webview captcha failed: error:slider_detected;non_interactive")
		},
	)
	if err == nil {
		t.Fatal("expected error")
	}
	if len(goV2Calls) != 1 {
		t.Fatalf("goV2Calls = %v, want [2]", goV2Calls)
	}
	if len(wbvModes) != 1 || wbvModes[0] != "auto" {
		t.Fatalf("wbvModes = %v, want [auto]", wbvModes)
	}
}
