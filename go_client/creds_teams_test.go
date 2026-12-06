package main

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	neturl "net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// fakeTeams отвечает как живой сервис и проверяет, что токен каждого шага
// доходит до следующего.
func fakeTeams(t *testing.T, serverNow time.Time, lastReply string) teamsPost {
	return func(_ context.Context, url, _, body string, headers map[string]string) (map[string]interface{}, string, error) {
		form, _ := neturl.ParseQuery(body)
		want := func(got, expected string) {
			t.Helper()
			if got != expected {
				t.Errorf("%s: got %q, want %q", url, got, expected)
			}
		}
		var reply string
		switch {
		case strings.HasSuffix(url, "/auth/guest"):
			reply = `{"status":{"code":20000},"results":{"sn":"x@guest","token":"G"}}`
		case strings.HasSuffix(url, "/startSession"):
			want(form.Get("a"), "G")
			want(form.Get("userSn"), "x@guest")
			reply = `{"response":{"statusCode":200,"data":{"aimsid":"AIM"}}}`
		case strings.HasSuffix(url, "/getAuthToken"):
			want(headers["X-Teams-Aimsid"], "AIM")
			reply = `{"results":{"token":"AUTH"}}`
		case form.Get("method") == "auth.anonymLogin":
			var data map[string]interface{}
			_ = json.Unmarshal([]byte(form.Get("session_data")), &data)
			if data["auth_token"] != "AUTH" {
				t.Errorf("auth_token = %v", data["auth_token"])
			}
			reply = `{"session_key":"SK"}`
		case form.Get("method") == "vchat.startConversation":
			want(form.Get("session_key"), "SK")
			want(form.Get("anonymToken"), "AUTH")
			reply = lastReply
		default:
			t.Fatalf("unexpected request %s", url)
		}
		var out map[string]interface{}
		if err := json.Unmarshal([]byte(reply), &out); err != nil {
			t.Fatal(err)
		}
		return out, serverNow.UTC().Format("Mon, 02 Jan 2006 15:04:05 GMT"), nil
	}
}

func TestMintTeamsCredentials(t *testing.T) {
	serverNow := time.Date(2030, 1, 1, 12, 0, 0, 0, time.UTC)
	// Часы устройства отстают на сутки: остаток жизни не должен измениться.
	deviceNow := serverNow.Add(-24 * time.Hour)
	reply := `{"turn_server":{"urls":["turn:192.0.2.1:19302","turn:192.0.2.2:19302?transport=udp"],` +
		`"username":"` + "1893528000" + `:u","credential":"p"}}` // serverNow + 8h

	creds, err := mintTeamsCredentials(context.Background(), fakeTeams(t, serverNow, reply), func() time.Time { return deviceNow })
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Join(creds.ServerAddrs, " "); got != "192.0.2.1:19302 192.0.2.2:19302" {
		t.Errorf("addresses = %q", got)
	}
	if got := creds.ExpiresAt.Sub(deviceNow); got != 8*time.Hour-teamsExpiryMargin {
		t.Errorf("lifetime = %v", got)
	}
}

func TestMintTeamsErrorHidesTokens(t *testing.T) {
	post := fakeTeams(t, time.Now(), `{"error_code":4,"error_msg":"Rate limit for token=SUPER_SECRET_123","statusText":"rejected LEAK_STATUS","reason":"cred LEAK_REASON","secret_token":"LEAK"}`)
	_, err := mintTeamsCredentials(context.Background(), post, time.Now)
	if err == nil || !errors.Is(err, errTeamsRateLimit) {
		t.Fatalf("err = %v, want errTeamsRateLimit", err)
	}
	msg := err.Error()
	if !strings.Contains(msg, "error_code=4") || !strings.Contains(msg, "category=rate_limit") {
		t.Fatalf("err = %q", msg)
	}
	for _, secret := range []string{"SUPER_SECRET_123", "LEAK_STATUS", "LEAK_REASON", "LEAK"} {
		if strings.Contains(msg, secret) {
			t.Fatalf("secret %q leaked into error: %q", secret, msg)
		}
	}
}

type errReader struct{ err error }

func (e errReader) Read([]byte) (int, error) { return 0, e.err }

func TestTeamsHTTP429TriggersLockout(t *testing.T) {
	for _, tc := range []struct {
		name string
		body io.Reader
	}{
		{"empty body", strings.NewReader("")},
		{"plain text", strings.NewReader("Too Many Requests")},
		{"json body", strings.NewReader(`{"error_msg":"Too Many Requests secret=HIDDEN429"}`)},
		{"body read error", errReader{io.ErrUnexpectedEOF}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			mints := withFakeSource(t, func(_ context.Context, _, _, _ string, _ map[string]string) (map[string]interface{}, string, error) {
				return readTeamsHTTPResponse(429, tc.body, "")
			})
			_, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0)
			if err == nil || !errors.Is(err, errTeamsRateLimit) || strings.Contains(err.Error(), "HIDDEN429") {
				t.Fatalf("err = %v", err)
			}
			if *mints != 1 {
				t.Fatalf("mints = %d, want 1", *mints)
			}
			if _, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0); err == nil {
				t.Fatal("expected lockout error")
			}
			if *mints != 1 {
				t.Fatalf("mints during lockout = %d, want 1", *mints)
			}
		})
	}

	t.Run("429 arms lockout even when ctx cancels concurrently", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		mints := withFakeSource(t, func(_ context.Context, _, _, _ string, _ map[string]string) (map[string]interface{}, string, error) {
			cancel()
			return readTeamsHTTPResponse(429, errReader{io.ErrUnexpectedEOF}, "")
		})
		if _, err := fetchTeamsCredentials(ctx, teamsLinkPlaceholder, 0); !errors.Is(err, errTeamsRateLimit) {
			t.Fatalf("err = %v, want errTeamsRateLimit", err)
		}
		if _, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0); err == nil {
			t.Fatal("expected lockout after cancelled 429")
		}
		if *mints != 1 {
			t.Fatalf("mints after cancelled 429 = %d, want 1", *mints)
		}
	})
}

func TestTeamsAuthModeSurvivesNormalization(t *testing.T) {
	previous := getVkAuthMode()
	defer setVkAuthMode(previous)
	for in, want := range map[string]string{"Teams": "teams", "anonymous": "anonymous", "account": "account", "": "account"} {
		if got := setVkAuthMode(in); got != want {
			t.Errorf("setVkAuthMode(%q) = %q, want %q", in, got, want)
		}
	}
}

// withFakeSource подменяет сеть и сбрасывает ограничения между тестами.
func withFakeSource(t *testing.T, post teamsPost) *int {
	t.Helper()
	mints := 0
	previousPost, previousDelay := teamsNewPost, teamsRetryDelay
	reset := func() {
		teamsLastFetch, teamsLockedUntil, teamsRecent = time.Time{}, time.Time{}, nil
		setTeamsCacheFile("")
		teamsStoreMu.Lock()
		teamsTrackUse, teamsOwnPending = false, map[string]teamsCredIdentity{}
		teamsStoreMu.Unlock()
	}
	reset()
	teamsRetryDelay = time.Millisecond
	teamsNewPost = func() (teamsPost, error) { mints++; return post, nil }
	t.Cleanup(func() {
		teamsNewPost, teamsRetryDelay = previousPost, previousDelay
		reset()
	})
	return &mints
}

func goodTurnReply() string {
	return `{"turn_server":{"urls":["turn:192.0.2.1:19302"],"username":"` +
		strconv.FormatInt(time.Now().Add(8*time.Hour).Unix(), 10) + `:u","credential":"p"}}`
}

func TestTeamsDiskCacheSurvivesRestartAndDrop(t *testing.T) {
	mints := withFakeSource(t, fakeTeams(t, time.Now(), goodTurnReply()))
	setTeamsCacheFile(filepath.Join(t.TempDir(), "creds.json"))
	fetch := func(streamID int) {
		t.Helper()
		if _, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, streamID); err != nil {
			t.Fatal(err)
		}
	}
	fetch(100)
	fetch(100) // как после перезапуска процесса: из файла
	if *mints != 1 {
		t.Fatalf("mints = %d, want 1", *mints)
	}
	fetch(200) // другая группа — свои креды
	dropTeamsStored(getCacheID(100))
	fetch(100)
	if *mints != 3 {
		t.Fatalf("mints = %d, want 3", *mints)
	}
	if _, ok := loadTeamsStored(getCacheID(100), time.Now().Add(7*time.Hour)); !ok {
		t.Error("entry with 50 min left not reused")
	}
	if _, ok := loadTeamsStored(getCacheID(100), time.Now().Add(8*time.Hour-teamsExpiryMargin-teamsReuseMinLeft)); ok {
		t.Error("entry about to expire reused")
	}
	info, err := os.Stat(teamsCacheFile)
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Errorf("cache file mode: %v %v", info, err)
	}
}

// Креды, на которых за запуск не поднялся ни один поток, следующий запуск
// выбрасывает; подтверждённые — берёт снова.
func TestTeamsPendingCredsDroppedNextRun(t *testing.T) {
	mints := withFakeSource(t, fakeTeams(t, time.Now(), goodTurnReply()))
	setTeamsCacheFile(filepath.Join(t.TempDir(), "creds.json"))
	fetch := func() TurnCredentials {
		t.Helper()
		tc, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 100)
		if err != nil {
			t.Fatal(err)
		}
		return tc
	}
	newRun := func() {
		teamsStoreMu.Lock()
		teamsTrackUse, teamsOwnPending = true, map[string]teamsCredIdentity{}
		teamsStoreMu.Unlock()
		teamsLastFetch = time.Time{}
	}

	newRun()
	fetch() // новый гость, запись на проверке
	fetch() // тот же запуск: своя запись, не выбрасываем
	if *mints != 1 {
		t.Fatalf("mints = %d, want 1", *mints)
	}

	newRun()
	tc2 := fetch() // прошлый запуск поток не поднял — новый гость
	if *mints != 2 {
		t.Fatalf("mints = %d, want 2", *mints)
	}
	confirmTeamsStored(getCacheID(100), tc2.Username, tc2.Password)

	newRun()
	fetch() // подтверждённые креды берём снова
	if *mints != 2 {
		t.Fatalf("mints = %d, want 2 after confirmed run", *mints)
	}
}

func TestTeamsStaleSnapshotCannotConfirmOrInvalidateReplacement(t *testing.T) {
	prevMode := getVkAuthMode()
	setVkAuthMode(vkAuthModeTeams)
	t.Cleanup(func() { setVkAuthMode(prevMode) })

	var seq atomic.Int32
	mints := withFakeSource(t, func(ctx context.Context, url, ct, body string, headers map[string]string) (map[string]interface{}, string, error) {
		n := seq.Load()
		reply := `{"turn_server":{"urls":["turn:192.0.2.1:19302"],"username":"` +
			strconv.FormatInt(time.Now().Add(8*time.Hour).Unix(), 10) + `:u` + strconv.Itoa(int(n)) +
			`","credential":"p` + strconv.Itoa(int(n)) + `"}}`
		return fakeTeams(t, time.Now(), reply)(ctx, url, ct, body, headers)
	})
	setTeamsCacheFile(filepath.Join(t.TempDir(), "creds.json"))
	const streamID = 8200
	t.Cleanup(func() { getStreamCache(streamID).invalidate(streamID) })

	enableTeamsUseTracking()
	seq.Store(1)
	u1, p1, _, err := getVkCredsCached(context.Background(), teamsLinkPlaceholder, streamID)
	if err != nil {
		t.Fatal(err)
	}

	getStreamCache(streamID).invalidateIfMatch(streamID, u1, p1)
	teamsLastFetch = time.Time{}
	seq.Store(2)
	u2, p2, _, err := getVkCredsCached(context.Background(), teamsLinkPlaceholder, streamID)
	if err != nil {
		t.Fatal(err)
	}
	if u1 == u2 || *mints != 2 {
		t.Fatalf("expected distinct replacement creds, u1=%q u2=%q mints=%d", u1, u2, *mints)
	}

	confirmTeamsStored(getCacheID(streamID), u1, p1)
	teamsStoreMu.Lock()
	e2 := readTeamsStoreLocked()[strconv.Itoa(getCacheID(streamID))]
	teamsStoreMu.Unlock()
	if !e2.Pending || e2.Creds.Username != u2 {
		t.Fatalf("stale confirm cleared Pending on replacement: %+v", e2)
	}

	for i := 0; i < maxCacheErrors+2; i++ {
		if handleAuthError(streamID, u1, p1) {
			t.Fatalf("stale auth error invalidated replacement at attempt %d", i+1)
		}
	}
	c := getStreamCache(streamID)
	c.mutex.RLock()
	curUser, curPass := c.creds.Username, c.creds.Password
	c.mutex.RUnlock()
	if curUser != u2 || curPass != p2 {
		t.Fatalf("replacement in-memory creds mutated: (%q,%q) != (%q,%q)", curUser, curPass, u2, p2)
	}
	confirmTeamsStored(getCacheID(streamID), u2, p2)
	teamsStoreMu.Lock()
	e2Confirmed := readTeamsStoreLocked()[strconv.Itoa(getCacheID(streamID))]
	teamsStoreMu.Unlock()
	if e2Confirmed.Pending {
		t.Fatal("matching snapshot confirm did not clear Pending")
	}
}

func TestTeamsRetriesTransientErrors(t *testing.T) {
	good := fakeTeams(t, time.Now(), goodTurnReply())
	failures := 2
	withFakeSource(t, func(ctx context.Context, url, ct, body string, h map[string]string) (map[string]interface{}, string, error) {
		if failures > 0 {
			failures--
			return nil, "", errors.New("connection reset")
		}
		return good(ctx, url, ct, body, h)
	})
	if _, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0); err != nil {
		t.Fatal(err)
	}
}

func TestTeamsStopsOnRateLimitAndBudget(t *testing.T) {
	mints := withFakeSource(t, fakeTeams(t, time.Now(), `{"error_code":4,"error_msg":"Rate limit"}`))
	for i := 0; i < 3; i++ {
		if _, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0); err == nil {
			t.Fatal("want error")
		}
	}
	if *mints != 1 {
		t.Fatalf("mints during lockout = %d, want 1", *mints)
	}

	teamsLockedUntil, teamsRecent = time.Time{}, nil
	for i := 0; i < teamsBudget; i++ {
		teamsRecent = append(teamsRecent, time.Now())
	}
	if err := teamsWait(context.Background(), 1); err == nil {
		t.Fatal("budget not enforced")
	}
}

// Живая проверка: TEAMS_LIVE=1 go test -run TeamsLive -v
// Создаёт одного гостя и один звонок.
func TestTeamsLive(t *testing.T) {
	if os.Getenv("TEAMS_LIVE") != "1" {
		t.Skip("нужен TEAMS_LIVE=1")
	}
	creds, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("TURN %v, expires in %v", creds.ServerAddrs, time.Until(creds.ExpiresAt))
}

type scriptedPacketConn struct {
	incoming [][]byte
	written  [][]byte
	peer     net.Addr
}

func (s *scriptedPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	if len(s.incoming) == 0 {
		return 0, nil, io.EOF
	}
	pkt := s.incoming[0]
	s.incoming = s.incoming[1:]
	n := copy(p, pkt)
	return n, s.peer, nil
}

func (s *scriptedPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	cp := append([]byte(nil), p...)
	s.written = append(s.written, cp)
	return len(p), nil
}

func (s *scriptedPacketConn) Close() error                       { return nil }
func (s *scriptedPacketConn) LocalAddr() net.Addr                { return s.peer }
func (s *scriptedPacketConn) SetDeadline(time.Time) error        { return nil }
func (s *scriptedPacketConn) SetReadDeadline(time.Time) error    { return nil }
func (s *scriptedPacketConn) SetWriteDeadline(time.Time) error   { return nil }

func TestDirectConnConfirmsTeamsOnlyOnFirstAuthenticatedReply(t *testing.T) {
	prevMode := getVkAuthMode()
	setVkAuthMode(vkAuthModeTeams)
	t.Cleanup(func() { setVkAuthMode(prevMode) })

	withFakeSource(t, fakeTeams(t, time.Now(), goodTurnReply()))
	setTeamsCacheFile(filepath.Join(t.TempDir(), "creds.json"))
	enableTeamsUseTracking()

	const streamID = 8300
	cacheID := getCacheID(streamID)
	tc, err := fetchTeamsCredentials(context.Background(), teamsLinkPlaceholder, streamID)
	if err != nil {
		t.Fatal(err)
	}

	isPending := func() bool {
		teamsStoreMu.Lock()
		defer teamsStoreMu.Unlock()
		return readTeamsStoreLocked()[strconv.Itoa(cacheID)].Pending
	}
	if !isPending() {
		t.Fatal("freshly minted Teams creds must start Pending=true")
	}

	wrapKey, err := deriveWrapKey("test-direct-password")
	if err != nil {
		t.Fatal(err)
	}
	wrongKey, err := deriveWrapKey("wrong-password")
	if err != nil {
		t.Fatal(err)
	}

	clientCfg, err := NewObfsConfig("unified")
	if err != nil {
		t.Fatal(err)
	}
	clientState, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}
	serverCfg, err := NewObfsConfig("unified")
	if err != nil {
		t.Fatal(err)
	}
	serverState, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}
	wrongState, err := NewObfsState()
	if err != nil {
		t.Fatal(err)
	}

	wrongKeyPkt, err := obfsWrapPacket(wrongKey, []byte("forged"), serverCfg, wrongState)
	if err != nil {
		t.Fatal(err)
	}
	validReply1, err := obfsWrapPacket(wrapKey, []byte("server-reply-1"), serverCfg, serverState)
	if err != nil {
		t.Fatal(err)
	}
	validReply2, err := obfsWrapPacket(wrapKey, []byte("server-reply-2"), serverCfg, serverState)
	if err != nil {
		t.Fatal(err)
	}

	peerAddr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56003}
	relay := &scriptedPacketConn{
		peer: peerAddr,
		incoming: [][]byte{
			[]byte("not-rtp-garbage"),
			wrongKeyPkt,
		},
	}
	var callbackCalls atomic.Int32
	conn := &obfsDirectConn{
		relay:      relay,
		peer:       peerAddr,
		wrapKey:    wrapKey,
		cfg:        clientCfg,
		writeState: clientState,
		onFirstAuthenticatedRead: func() {
			callbackCalls.Add(1)
			confirmTeamsStored(cacheID, tc.Username, tc.Password)
		},
	}

	// 1. Outgoing writes (SendAuth / RequestRawConfig) must not clear Pending.
	if _, err := conn.Write([]byte("AUTH:device:pass")); err != nil {
		t.Fatal(err)
	}
	if !isPending() || callbackCalls.Load() != 0 {
		t.Fatalf("outgoing write prematurely confirmed Teams creds (pending=%v calls=%d)", isPending(), callbackCalls.Load())
	}

	// 2. Non-RTP garbage and wrong-key packets must not clear Pending.
	buf := make([]byte, 1600)
	if _, err := conn.Read(buf); !errors.Is(err, io.EOF) {
		t.Fatalf("expected EOF after invalid packets, got %v", err)
	}
	if !isPending() || callbackCalls.Load() != 0 {
		t.Fatalf("invalid packets prematurely confirmed Teams creds (pending=%v calls=%d)", isPending(), callbackCalls.Load())
	}

	// 3. First genuine authenticated packet decrypts and confirms Pending -> false.
	// Replay of validReply1 is rejected; validReply2 does not fire sync.Once a second time.
	relay.incoming = [][]byte{validReply1, validReply1, validReply2}
	n, err := conn.Read(buf)
	if err != nil {
		t.Fatalf("read validReply1: %v", err)
	}
	if string(buf[:n]) != "server-reply-1" {
		t.Fatalf("got %q, want server-reply-1", string(buf[:n]))
	}
	if isPending() || callbackCalls.Load() != 1 {
		t.Fatalf("expected Pending=false and 1 callback, got pending=%v calls=%d", isPending(), callbackCalls.Load())
	}

	n, err = conn.Read(buf)
	if err != nil {
		t.Fatalf("read validReply2 after dropped replay: %v", err)
	}
	if string(buf[:n]) != "server-reply-2" {
		t.Fatalf("got %q, want server-reply-2 (replay should be skipped)", string(buf[:n]))
	}
	if callbackCalls.Load() != 1 {
		t.Fatalf("onFirstAuthenticatedRead fired %d times, want 1", callbackCalls.Load())
	}
}

func TestAcquireInitialGroupCredsRetriesAfterRateLimitAndRespectsCancel(t *testing.T) {
	t.Run("retries after rate limit and succeeds", func(t *testing.T) {
		attempts := 0
		fetch := func(_ context.Context, _ string, _ int) (string, string, []string, error) {
			attempts++
			if attempts < 3 {
				return "", "", nil, errTeamsRateLimit
			}
			return "u", "p", []string{"192.0.2.1:19302"}, nil
		}
		creds, err := acquireInitialGroupCreds(
			context.Background(),
			2,
			teamsLinkPlaceholder,
			200,
			fetch,
			func() time.Duration { return time.Millisecond },
		)
		if err != nil {
			t.Fatalf("acquireInitialGroupCreds failed: %v", err)
		}
		if attempts != 3 || creds.User != "u" || creds.Pass != "p" || creds.CacheStreamID != 200 {
			t.Fatalf("unexpected result attempts=%d creds=%+v", attempts, creds)
		}
	})

	t.Run("respects ctx cancel during lockout wait", func(t *testing.T) {
		ctx, cancel := context.WithCancel(context.Background())
		go func() {
			time.Sleep(20 * time.Millisecond)
			cancel()
		}()
		start := time.Now()
		_, err := acquireInitialGroupCreds(
			ctx,
			3,
			teamsLinkPlaceholder,
			300,
			func(_ context.Context, _ string, _ int) (string, string, []string, error) {
				return "", "", nil, errTeamsRateLimit
			},
			func() time.Duration { return time.Minute },
		)
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("err = %v, want context.Canceled", err)
		}
		if time.Since(start) > 2*time.Second {
			t.Fatalf("lockout wait ignored ctx cancel: took %v", time.Since(start))
		}
	})

	t.Run("WorkerGroup closes signalReady on early credential failure", func(t *testing.T) {
		prevMode := getVkAuthMode()
		setVkAuthMode(vkAuthModeTeams)
		t.Cleanup(func() { setVkAuthMode(prevMode) })

		withFakeSource(t, func(_ context.Context, _, _, _ string, _ map[string]string) (map[string]interface{}, string, error) {
			return nil, "", errors.New("permanent test failure")
		})
		setTeamsCacheFile(filepath.Join(t.TempDir(), "creds.json"))

		signalReady := make(chan struct{})
		var pauseFlag int32
		tp := &TurnParams{Hashes: []string{teamsLinkPlaceholder}}
		WorkerGroup(
			context.Background(),
			newNetworkNotifier(),
			2,
			0,
			tp,
			&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 56000},
			nil,
			"9000",
			false,
			nil,
			[]int{10},
			&pauseFlag,
			"dev",
			"pass",
			NewStats(),
			nil,
			signalReady,
		)
		select {
		case <-signalReady:
		default:
			t.Fatal("WorkerGroup returned early without closing signalReady (cascade deadlock)")
		}
	})
}
