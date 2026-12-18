package main

import (
	"context"
	"errors"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func assertDelay(t *testing.T, got time.Duration, minimum, maximum time.Duration) {
	t.Helper()
	if got < minimum || got >= maximum {
		t.Fatalf("delay %v outside [%v, %v)", got, minimum, maximum)
	}
}

func TestWorkerRetriesBackOffAndResetAfterEstablishedSession(t *testing.T) {
	var r workerRetryState
	first := r.next(false, 0, false)
	assertDelay(t, first.delay, 500*time.Millisecond, time.Second)
	// A transient failure no longer waits the previous minimum five seconds.
	if first.refreshQuotaCreds {
		t.Fatal("ordinary failure requested quota credentials")
	}
	for _, base := range []time.Duration{time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second, 8 * time.Second} {
		assertDelay(t, r.next(false, 0, false).delay, base, base+500*time.Millisecond)
	}
	assertDelay(t, r.next(false, 2*time.Minute, false).delay, 500*time.Millisecond, time.Second)
}

func TestQuotaRetriesRefreshOnlyRepeatedAnonymousFailures(t *testing.T) {
	var r workerRetryState
	for i, base := range []time.Duration{2 * time.Second, 4 * time.Second, 8 * time.Second, 16 * time.Second, 30 * time.Second, 30 * time.Second} {
		p := r.next(true, 0, false)
		assertDelay(t, p.delay, base, base+time.Second)
		if p.refreshQuotaCreds != (i > 0) {
			t.Fatalf("quota attempt %d refresh=%v", i+1, p.refreshQuotaCreds)
		}
	}
	// A different error breaks the consecutive quota streak.
	r.next(false, 0, false)
	if p := r.next(true, 0, false); p.refreshQuotaCreds || p.delay >= 3*time.Second {
		t.Fatalf("quota streak not reset: %+v", p)
	}
	for i := 0; i < 4; i++ {
		if r.next(true, 0, true).refreshQuotaCreds {
			t.Fatal("account mode must not trigger unattended credential refresh")
		}
	}
}

func TestRetryWaitAndQueuedCredentialRequestCancelPromptly(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := waitForRetry(ctx, time.Hour); !errors.Is(err, context.Canceled) {
		t.Fatalf("retry wait: %v", err)
	}
	g := newCredentialRequestGate()
	if err := g.acquire(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
	defer g.release()
	queuedCtx, queuedCancel := context.WithCancel(context.Background())
	defer queuedCancel()
	started := make(chan struct{})
	done := make(chan error, 1)
	go func() {
		close(started)
		done <- g.acquire(queuedCtx, 0)
	}()
	<-started
	select {
	case err := <-done:
		t.Fatalf("queued request returned before cancellation: %v", err)
	case <-time.After(20 * time.Millisecond):
	}
	queuedCancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("queued request: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("cancelled request waited for the active request to finish")
	}
}

func TestCredentialGateSerializesAndSpacesRequests(t *testing.T) {
	g := newCredentialRequestGate()
	if err := g.acquire(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
	firstHeld := true
	acquired := make(chan time.Time, 1)
	releaseSecond := make(chan struct{})
	done := make(chan struct{})
	const interval = 60 * time.Millisecond
	go func() {
		defer close(done)
		if err := g.acquire(context.Background(), interval); err != nil {
			return
		}
		acquired <- time.Now()
		<-releaseSecond
		g.release()
	}()
	defer func() {
		if firstHeld {
			g.release()
		}
		close(releaseSecond)
		<-done
	}()
	select {
	case <-acquired:
		t.Fatal("two credential requests overlapped")
	case <-time.After(20 * time.Millisecond):
	}
	releasedAt := time.Now()
	g.release()
	firstHeld = false
	select {
	case at := <-acquired:
		if elapsed := at.Sub(releasedAt); elapsed < interval {
			t.Fatalf("spacing shortened: %v", elapsed)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("next request never acquired the gate")
	}
}

func TestCredentialGateCancellationDuringSpacingReleasesToken(t *testing.T) {
	g := newCredentialRequestGate()
	if err := g.acquire(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
	g.release()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- g.acquire(ctx, time.Hour) }()
	deadline := time.Now().Add(time.Second)
	for len(g.token) == 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if len(g.token) == 0 {
		t.Fatal("request did not enter spacing")
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatalf("spacing: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("spacing ignored cancellation")
	}
	if err := g.acquire(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
	g.release()
}

func TestConcurrentQuotaRefreshFailuresShareCooldownOutcome(t *testing.T) {
	var gate credentialRefreshCooldown
	var calls atomic.Int32
	entered := make(chan struct{})
	finish := make(chan struct{})
	refresh := func() bool {
		if calls.Add(1) == 1 {
			close(entered)
		}
		<-finish
		return false
	}
	const workers = 9
	results := make(chan bool, workers)
	go func() { results <- gate.run(context.Background(), refresh) }()
	<-entered
	var started sync.WaitGroup
	started.Add(workers - 1)
	for i := 1; i < workers; i++ {
		go func() {
			started.Done()
			results <- gate.run(context.Background(), refresh)
		}()
	}
	started.Wait()
	close(finish)
	for i := 0; i < workers; i++ {
		if <-results {
			t.Fatal("failed refresh was reported as successful")
		}
	}
	if got := calls.Load(); got != 1 {
		t.Fatalf("concurrent failures issued %d refreshes, want one", got)
	}
	if gate.run(context.Background(), func() bool { t.Fatal("failed refresh cooldown ignored"); return true }) {
		t.Fatal("cooldown lost the failed outcome")
	}
	// Expiry permits a fresh attempt; callers then share its successful outcome.
	gate.lastFinished = time.Now().Add(-16 * time.Second)
	if !gate.run(context.Background(), func() bool { return true }) {
		t.Fatal("refresh stayed blocked after cooldown")
	}
	if !gate.run(context.Background(), func() bool { t.Fatal("successful refresh cooldown ignored"); return false }) {
		t.Fatal("cooldown lost the successful outcome")
	}
}

func TestUnreachableRetriesStartFastThenBackOffToThirtySeconds(t *testing.T) {
	var r workerRetryState
	first := r.nextForError(false, true, 0, false)
	assertDelay(t, first.delay, 500*time.Millisecond, time.Second)
	if first.refreshQuotaCreds {
		t.Fatal("unreachable error requested quota credentials")
	}
	for _, base := range []time.Duration{
		2 * time.Second,
		4 * time.Second,
		8 * time.Second,
		16 * time.Second,
		30 * time.Second,
		30 * time.Second,
	} {
		p := r.nextForError(false, true, 0, false)
		assertDelay(t, p.delay, base, base+time.Second)
	}
	// An ordinary error breaks the consecutive unreachable streak.
	r.nextForError(false, false, 0, false)
	assertDelay(t, r.nextForError(false, true, 0, false).delay, 500*time.Millisecond, time.Second)
	// A working session longer than 10s resets the unreachable streak without requiring a full minute.
	for i := 0; i < 6; i++ {
		r.nextForError(false, true, 0, false)
	}
	assertDelay(t, r.nextForError(false, true, 50*time.Second, false).delay, 500*time.Millisecond, time.Second)
	// Quota streak still uses the 1-minute threshold.
	r.nextForError(true, false, 0, false)
	if p := r.nextForError(true, false, 50*time.Second, false); !p.refreshQuotaCreds {
		t.Fatal("50s session must not reset quota streak")
	}

	port486Err := "relay write: write udp 100.64.0.1:33486->198.51.100.1:19302: write: network is unreachable"
	if isTurnQuotaError(port486Err) {
		t.Fatalf("ephemeral port 33486 must not match TURN quota: %q", port486Err)
	}
	for _, s := range []string{
		"allocate error response (error 486: allocation quota reached)",
		"turn квота: allocate error response (error 486)",
		"allocation quota exceeded",
	} {
		if !isTurnQuotaError(s) {
			t.Fatalf("expected TURN quota classification for %q", s)
		}
	}

	for _, s := range []string{
		port486Err,
		"dial udp: connect: no route to host",
		"write udp: network is down",
	} {
		if !isNetworkUnreachableError(s) {
			t.Fatalf("expected unreachable classification for %q", s)
		}
	}
	if isNetworkUnreachableError("i/o timeout") {
		t.Fatal("timeout must not be classified as network unreachable")
	}
}

func TestGroupQuotaTrackerCountsDistinctWorkersPerCredentials(t *testing.T) {
	var tracker groupQuotaTracker
	if got := tracker.record(1, "", "p1"); got != 0 {
		t.Fatalf("empty user count = %d, want 0", got)
	}
	if got := tracker.record(1, "u1", "p1"); got != 1 {
		t.Fatalf("first worker count = %d, want 1", got)
	}
	if got := tracker.record(1, "u1", "p1"); got != 1 {
		t.Fatalf("same worker repeated count = %d, want 1", got)
	}
	if got := tracker.record(2, "u1", "p1"); got != 2 {
		t.Fatalf("second distinct worker count = %d, want 2", got)
	}
	if got := tracker.record(3, "u1", "p1"); got != 3 {
		t.Fatalf("third distinct worker count = %d, want 3", got)
	}
	// Rotating credentials starts a fresh worker set.
	if got := tracker.record(4, "u2", "p2"); got != 1 {
		t.Fatalf("rotated creds count = %d, want 1", got)
	}
	// Empty username does not clobber existing state.
	if got := tracker.record(5, "", ""); got != 0 {
		t.Fatalf("empty creds after rotation = %d, want 0", got)
	}
	if got := tracker.record(5, "u2", "p2"); got != 2 {
		t.Fatalf("second worker after empty call = %d, want 2", got)
	}
}

func TestCredsIdentityChangedHandlesEmptyAndRotation(t *testing.T) {
	if credsIdentityChanged("", "", "", "") {
		t.Fatal("empty current credentials must not report changed")
	}
	if credsIdentityChanged("", "p1", "u1", "p1") {
		t.Fatal("empty current username must not report changed")
	}
	if credsIdentityChanged("u1", "p1", "u1", "p1") {
		t.Fatal("identical credentials reported changed")
	}
	if !credsIdentityChanged("u2", "p2", "u1", "p1") {
		t.Fatal("rotated credentials not detected")
	}
	if !credsIdentityChanged("u1", "p2", "u1", "p1") {
		t.Fatal("password rotation not detected")
	}
	if !credsIdentityChanged("u1", "p1", "", "") {
		t.Fatal("initial non-empty credentials vs empty must report changed")
	}
}

func TestWorkerErrorHintMatchesTeamsAndNetworkDown(t *testing.T) {
	prevMode := getVkAuthMode()
	t.Cleanup(func() { setVkAuthMode(prevMode) })

	if got := workerErrorHint(errors.New("write udp: network is down")); got == "" {
		t.Fatal("expected hint for network is down")
	}

	setVkAuthMode(vkAuthModeTeams)
	teamsHint := workerErrorHint(errors.New("TURN квота: error 486: Allocation Quota Reached"))
	if teamsHint == "" || teamsHint == "VK исчерпал TURN-слоты — уменьшите потоки или смените VK-хеш/аккаунт" {
		t.Fatalf("unexpected VK Teams quota hint: %q", teamsHint)
	}

	setVkAuthMode("anonymous")
	anonHint := workerErrorHint(errors.New("TURN квота: error 486: Allocation Quota Reached"))
	if anonHint != "VK исчерпал TURN-слоты — уменьшите потоки или смените VK-хеш/аккаунт" {
		t.Fatalf("unexpected anonymous quota hint: %q", anonHint)
	}
}
