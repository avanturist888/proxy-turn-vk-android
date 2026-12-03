package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	neturl "net/url"
	"strings"
	"testing"
)

func TestHandleTurnCredsLogsRedactInviteLink(t *testing.T) {
	const invite = "Zq9xKp3LmN7rT2vW8yB4cD6eF1gH5jA0sU3iO7pQ2wE"
	var buf bytes.Buffer
	prevOut := log.Writer()
	log.SetOutput(&buf)
	t.Cleanup(func() {
		log.SetOutput(prevOut)
		drainTurnCredsResult()
	})

	// 1. Valid TURN_CREDS payload.
	raw, _ := json.Marshal(turnCredsPayload{
		User: "tu",
		Pass: "tp",
		URLs: []string{"turn:192.0.2.1:3478?transport=udp"},
	})
	handleTurnCredsStdinLine("TURN_CREDS|" + invite + "|" + base64.StdEncoding.EncodeToString(raw))

	// 2. Rejected empty-fields TURN_CREDS payload.
	emptyRaw, _ := json.Marshal(turnCredsPayload{User: "", Pass: "", URLs: nil})
	handleTurnCredsStdinLine("TURN_CREDS|" + invite + "|" + base64.StdEncoding.EncodeToString(emptyRaw))

	logged := buf.String()
	wantTag := linkLogTag(invite)
	if !strings.HasPrefix(wantTag, "#") || len(wantTag) != 7 {
		t.Fatalf("unexpected linkLogTag: %q", wantTag)
	}
	if !strings.Contains(logged, wantTag) {
		t.Fatalf("expected SHA-256 tag %s in Go logs:\n%s", wantTag, logged)
	}
	for _, leak := range []string{invite, invite[:8]} {
		if strings.Contains(logged, leak) {
			t.Fatalf("Go TURN_CREDS log leaked invite bytes %q:\n%s", leak, logged)
		}
	}
}

func TestVKCallsNetErrorStripsURLSecretsAndPreservesRateLimitCode(t *testing.T) {
	const (
		tok    = "ANON_TOKEN_SECRET_123456"
		invite = "Zq9xKp3LmN7rT2vW8yB4cD6eF1gH5jA0"
		sec    = "APP_SECRET_987654"
	)
	rawErr := &neturl.Error{
		Op:  "Post",
		URL: "https://api.vk.me/method/calls.getCallPreview?anonymous_token=" + tok + "&vk_join_link=https://vk.com/call/join/" + invite + "&secret=" + sec,
		Err: errors.New("EOF"),
	}
	wrapped := newVKCallsFailure("calls.getCallPreview", vkCallsFailureNetwork, fmt.Errorf("request failed: %w", sanitizeVKCallsNetErr(rawErr)))
	msg := wrapped.Error()
	for _, leak := range []string{tok, invite, sec, "anonymous_token", "vk_join_link"} {
		if strings.Contains(msg, leak) {
			t.Fatalf("VKCalls failure leaked %q: %s", leak, msg)
		}
	}
	if !strings.Contains(msg, "EOF") {
		t.Fatalf("expected underlying EOF preserved: %s", msg)
	}

	if status, _ := classifyHashCheckError(fmt.Errorf("VK API error_code:29")); status != "limited" {
		t.Fatalf("error_code:29 must classify as limited, got %q", status)
	}
}
