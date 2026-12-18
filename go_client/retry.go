package main

import (
	"context"
	"math/rand"
	"strings"
	"sync"
	"time"
)

// The first retry should not pay the penalty for a persistent outage. Keep
// exponential backoff, jitter and the separate TURN Allocate gate under load.
// Ported from upstream 0957a53/d021e6e without the new server's pong dependency.
type workerRetryState struct {
	failures            int
	quotaFailures       int
	unreachableFailures int
}

type workerRetryPlan struct {
	delay             time.Duration
	refreshQuotaCreds bool
}

func isTurnQuotaError(errLower string) bool {
	return strings.Contains(errLower, "turn квота") ||
		strings.Contains(errLower, "quota") ||
		strings.Contains(errLower, "error 486")
}

func isNetworkUnreachableError(errLower string) bool {
	return strings.Contains(errLower, "network is unreachable") ||
		strings.Contains(errLower, "no route to host") ||
		strings.Contains(errLower, "network is down")
}

func credsIdentityChanged(curUser, curPass, oldUser, oldPass string) bool {
	if curUser == "" {
		return false
	}
	return !sameCredsIdentity(curUser, curPass, oldUser, oldPass)
}

func (r *workerRetryState) next(quota bool, sessionAge time.Duration, accountMode bool) workerRetryPlan {
	return r.nextForError(quota, false, sessionAge, accountMode)
}

func (r *workerRetryState) nextForError(quota, unreachable bool, sessionAge time.Duration, accountMode bool) workerRetryPlan {
	if sessionAge > 10*time.Second {
		r.unreachableFailures = 0
	}
	if sessionAge > time.Minute {
		r.failures = 0
		r.quotaFailures = 0
	}
	r.failures++
	if quota {
		r.quotaFailures++
		r.unreachableFailures = 0
		return workerRetryPlan{
			delay:             retryBackoff(r.quotaFailures, 2*time.Second, 30*time.Second, time.Second),
			refreshQuotaCreds: r.quotaFailures >= 2 && !accountMode,
		}
	}
	r.quotaFailures = 0
	if unreachable {
		r.unreachableFailures++
		if r.unreachableFailures == 1 {
			// The first unreachable failure often happens on a stale socket right after
			// an interface switch while the new network is already up: retry quickly once.
			return workerRetryPlan{delay: retryBackoff(1, 500*time.Millisecond, 500*time.Millisecond, 500*time.Millisecond)}
		}
		// Consecutive unreachable failures mean fresh dials also lack a route (offline):
		// back off up to 30s to cut battery and log churn; NETWORK_CHANGED wakes
		// immediately when the screen is on (deferred until wake while screen is off).
		return workerRetryPlan{delay: retryBackoff(r.unreachableFailures-1, 2*time.Second, 30*time.Second, time.Second)}
	}
	r.unreachableFailures = 0
	return workerRetryPlan{delay: retryBackoff(r.failures, 500*time.Millisecond, 8*time.Second, 500*time.Millisecond)}
}

// groupQuotaTracker tracks distinct workers in one WorkerGroup that hit TURN
// error 486 against the same credentials snapshot. A single 486 may be a
// transient release lag; once two distinct workers hit 486 on the same
// credentials (e.g. stale allocations after an abrupt interface switch), the
// group refreshes credentials immediately instead of waiting for every worker
// to fail twice.
type groupQuotaTracker struct {
	mu      sync.Mutex
	user    string
	pass    string
	workers map[int]struct{}
}

func (t *groupQuotaTracker) record(workerID int, user, pass string) int {
	if user == "" {
		return 0
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if !sameCredsIdentity(t.user, t.pass, user, pass) {
		t.user = user
		t.pass = pass
		t.workers = make(map[int]struct{})
	}
	if t.workers == nil {
		t.workers = make(map[int]struct{})
	}
	t.workers[workerID] = struct{}{}
	return len(t.workers)
}

func retryBackoff(attempt int, first, maximum, jitter time.Duration) time.Duration {
	d := first
	for i := 1; i < attempt && d < maximum; i++ {
		d *= 2
	}
	if d > maximum {
		d = maximum
	}
	return d + time.Duration(rand.Int63n(int64(jitter)))
}

func waitForRetry(ctx context.Context, delay time.Duration) error {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return ctx.Err()
	}
}

// The token covers both spacing and the request itself. Waiting for another
// request must be cancellable too; a mutex cannot be revoked by Stop.
type credentialRequestGate struct {
	token        chan struct{}
	lastFinished time.Time
}

func newCredentialRequestGate() *credentialRequestGate {
	return &credentialRequestGate{token: make(chan struct{}, 1)}
}

func (g *credentialRequestGate) acquire(ctx context.Context, interval time.Duration) error {
	select {
	case <-ctx.Done():
		return ctx.Err()
	case g.token <- struct{}{}:
	}
	if err := ctx.Err(); err != nil {
		<-g.token
		return err
	}
	if !g.lastFinished.IsZero() {
		if err := waitForRetry(ctx, interval-time.Since(g.lastFinished)); err != nil {
			<-g.token
			return err
		}
	}
	return nil
}

func (g *credentialRequestGate) release() {
	g.lastFinished = time.Now()
	<-g.token
}

// Workers in one group share the outcome of a refresh, including failures.
// A failed VK request must not immediately be repeated by every queued worker.
type credentialRefreshCooldown struct {
	mu           sync.Mutex
	lastFinished time.Time
	succeeded    bool
}

func (g *credentialRefreshCooldown) run(ctx context.Context, refresh func() bool) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	if ctx.Err() != nil {
		return false
	}
	if !g.lastFinished.IsZero() && time.Since(g.lastFinished) < 15*time.Second {
		return g.succeeded
	}
	g.succeeded = refresh()
	g.lastFinished = time.Now()
	return g.succeeded
}
