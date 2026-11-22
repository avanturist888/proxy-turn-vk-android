package main

import (
	"context"
	"errors"
	"fmt"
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

func TestRunAutoCaptchaChainSkipsFinalGoV2OnPageFormatErrorAndUsesSingle7sWBV(t *testing.T) {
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
	if wbvCalls[0].mode != "auto" || wbvCalls[0].timeout != 7*time.Second {
		t.Fatalf("first WBV call = %+v, want auto with 7s timeout", wbvCalls[0])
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
			if timeout != 7*time.Second {
				t.Fatalf("auto timeout = %v, want 7s", timeout)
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
