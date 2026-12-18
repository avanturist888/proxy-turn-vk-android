package main

import (
	"context"
	"errors"
	"log"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const workersPerGroup = 9

// Режим аккаунта VK: у каждой ссылки свои TURN-креды и своя квота VK —
// 10 relay на ссылку, квоты разных ссылок независимы. По умолчанию 8:
// 2 relay запаса, пока VK не отпустил соединения, брошенные при смене сети.
// Пользователь может выбрать 1..10 (SettingsStore VK_ACCOUNT_*_WORKERS_PER_HASH).
const (
	accountDefaultWorkersPerHash = 8
	accountMaxWorkersPerHash     = 10
)

// clampAccountPerHash приводит «потоков на ссылку» к 1..10; 0 и меньше —
// значение по умолчанию (старые приложения флаг не передают).
func clampAccountPerHash(n int) int {
	if n <= 0 {
		return accountDefaultWorkersPerHash
	}
	if n > accountMaxWorkersPerHash {
		return accountMaxWorkersPerHash
	}
	return n
}

// accountWorkerPlan — сколько потоков запускать в режиме аккаунта и по сколько
// в группе. Группа = одна ссылка (WorkerGroup берёт хеш по номеру группы),
// поэтому групп не больше, чем ссылок, и квота ни одной ссылки не превышается.
// requested — общее число потоков (-n), которое передаёт приложение.
func accountWorkerPlan(requested, perHash, hashCount int) (total, groupSize int) {
	groupSize = clampAccountPerHash(perHash)
	if hashCount < 1 {
		hashCount = 1
	}
	total = requested
	if max := groupSize * hashCount; total > max {
		total = max
	}
	if total < 1 {
		total = 1
	}
	return total, groupSize
}

const allocateGateInterval = 100 * time.Millisecond

// WorkerGroup:
// Запускает 9 потоков с одними кредами. Ротации нет — работает до смерти воркеров.
func WorkerGroup(
	ctx context.Context,
	netNotifier *networkNotifier,
	groupID int,
	hashIndex int,
	tp *TurnParams,
	peer *net.UDPAddr,
	d *Dispatcher,
	localPort string,
	getConfig bool,
	configCh chan<- string,
	workerIDs []int,
	pauseFlag *int32,
	deviceID, password string,
	stats *Stats,
	waitReady <-chan struct{},
	signalReady chan<- struct{},
) {
	var signalOnce sync.Once
	closeSignalReady := func() {
		if signalReady != nil {
			signalOnce.Do(func() { close(signalReady) })
		}
	}
	// Гарантируем, что при раннем выходе группы (ошибка/отмена) следующие группы
	// в каскаде не зависнут навечно на ожидании waitReady.
	defer closeSignalReady()

	// Каскадный запуск: ждем свою очередь
	if waitReady != nil {
		log.Printf("[ГРУППА #%d] Ожидание сигнала от предыдущей группы...", groupID)
		select {
		case <-waitReady:
		case <-ctx.Done():
			return
		}
	}

	// Координатор конфига общий для всех групп (tp.cfgCoord): слот занимается
	// в RunSession уже после TURN+DTLS, поэтому упёршаяся в квоту или
	// медленная группа не блокирует остальные. Группа без getConfig его не трогает.
	var cfgCoord *configCoordinator
	if getConfig {
		cfgCoord = tp.cfgCoord
		if cfgCoord == nil {
			cfgCoord = &configCoordinator{}
		}
	}

	// Doze-mode пауза
	for atomic.LoadInt32(pauseFlag) != 0 {
		if ctx.Err() != nil {
			return
		}
		time.Sleep(1 * time.Second)
	}

	hash := tp.Hashes[hashIndex%len(tp.Hashes)]
	log.Printf("[ГРУППА #%d] Запрос кредов (ссылка %s)", groupID, linkLogTag(hash))

	credStreamID := groupID * 100
	creds, err := acquireInitialGroupCreds(ctx, groupID, hash, credStreamID, GetCreds, teamsLockoutRemaining)
	if err != nil {
		log.Printf("[ГРУППА #%d] Ошибка кредов: %v", groupID, err)
		return
	}

	log.Printf("[ГРУППА #%d] Креды OK, TURN: %v, %d воркеров", groupID, creds.TurnURLs, len(workerIDs))

	var wg sync.WaitGroup
	var credsMu sync.RWMutex
	var refreshCooldown credentialRefreshCooldown
	var quotaTracker groupQuotaTracker

	credsChanged := func(oldUser, oldPass string) bool {
		credsMu.RLock()
		curUser, curPass := creds.User, creds.Pass
		credsMu.RUnlock()
		return credsIdentityChanged(curUser, curPass, oldUser, oldPass)
	}

	refreshCreds := func(reason, failedUser, failedPass string) bool {
		return refreshCooldown.run(ctx, func() bool {
			if failedUser != "" {
				credsMu.RLock()
				curUser, curPass := creds.User, creds.Pass
				credsMu.RUnlock()
				if !sameCredsIdentity(curUser, curPass, failedUser, failedPass) {
					return true
				}
				getStreamCache(credStreamID).invalidateIfMatch(credStreamID, failedUser, failedPass)
			} else {
				getStreamCache(credStreamID).invalidate(credStreamID)
			}
			if getVkAuthMode() == "account" {
				invalidateInjectedTurnCreds(hash)
			}
			u, p, urls, refreshErr := GetCreds(ctx, hash, credStreamID)
			if refreshErr != nil {
				log.Printf("[TURN] Не удалось обновить креды после %s: %v", reason, refreshErr)
				return false
			}

			credsMu.Lock()
			creds = &Credentials{User: u, Pass: p, TurnURLs: urls, CacheStreamID: credStreamID}
			credsMu.Unlock()
			log.Printf("[TURN] Креды обновлены после %s, TURN urls=%d", reason, len(urls))
			return true
		})
	}

	// Сигнализируем следующей группе, что мы успешно запустились (креды получены + фора)
	if signalReady != nil {
		go func() {
			delayMs := 500 + rand.Intn(250)
			select {
			case <-time.After(time.Duration(delayMs) * time.Millisecond):
				closeSignalReady()
				log.Printf("[ГРУППА #%d] Успешный старт! Передача эстафеты следующей группе...", groupID)
			case <-ctx.Done():
				closeSignalReady()
			}
		}()
	}

	// Общий rate-limit на TURN Allocate по всей группе: не более одной новой
	// аллокации за тик, независимо от того, сколько воркеров сейчас готовы
	// её выполнить (стартовый stagger — отдельная вещь, см. workerDelay ниже —
	// он размазывает старт горутин, но не сами ретраи Allocate внутри уже
	// запущенных). Без этого на нестабильной сети несколько воркеров всё
	// равно накладываются друг на друга и вместе выжигают VK-квоту (error
	// 486) быстрее, чем должны. См. RunSession(allocateGate) в session.go и
	// комментарий там про free-turn-proxy — тот же приём.
	allocateTicker := time.NewTicker(allocateGateInterval)
	defer allocateTicker.Stop()

	for i, wid := range workerIDs {
		wg.Add(1)

		workerDelay := time.Duration(i) * 75 * time.Millisecond

		go func(wid int, delay time.Duration) {
			defer wg.Done()

			if delay > 0 {
				select {
				case <-time.After(delay):
				case <-ctx.Done():
					return
				}
			}

			attempt := 0
			var retry workerRetryState
			var lastCredsUser, lastCredsPass string

			for {
				if ctx.Err() != nil {
					return
				}

				var cc chan<- string
				if getConfig {
					cc = configCh
				}

				credsMu.RLock()
				credsSnapshot := *creds
				credsSnapshot.TurnURLs = cloneStringSlice(creds.TurnURLs)
				credsMu.RUnlock()

				if credsIdentityChanged(credsSnapshot.User, credsSnapshot.Pass, lastCredsUser, lastCredsPass) {
					retry = workerRetryState{}
				}
				lastCredsUser, lastCredsPass = credsSnapshot.User, credsSnapshot.Pass

				sessionCtx, cancelSession, startNetGen := netNotifier.Watch(ctx)
				sessionStarted := time.Now()
				_, sessErr := RunSession(sessionCtx, tp, peer, d, localPort,
					getConfig, cc, cfgCoord, wid, &credsSnapshot, deviceID, password, stats, allocateTicker.C)
				cancelSession()

				quotaRetry := false
				var retryPlan workerRetryPlan

				if ctx.Err() != nil {
					return
				}

				if netNotifier != nil && netNotifier.Generation() != startNetGen {
					retry = workerRetryState{}
					continue
				}

				if sessErr != nil {
					if ctx.Err() != nil {
						return
					}
					errStr := sessErr.Error()
					errStrLower := strings.ToLower(errStr)
					turnAllocAttrMissing := strings.Contains(errStrLower, "turn allocate") &&
						strings.Contains(errStrLower, "attribute not found")
					isTurnQuota := isTurnQuotaError(errStrLower)
					isUnreachable := isNetworkUnreachableError(errStrLower)
					accountMode := getVkAuthMode() == "account"
					staleCreds := credsChanged(credsSnapshot.User, credsSnapshot.Pass)
					quotaRetry = isTurnQuota
					retryPlan = retry.nextForError(quotaRetry, isUnreachable, time.Since(sessionStarted), accountMode)
					turnCredRefreshNeeded := !isTurnQuota && (turnAllocAttrMissing ||
						strings.Contains(errStrLower, "turn allocate auth") ||
						strings.Contains(errStrLower, "invalid credential") ||
						strings.Contains(errStrLower, "stale nonce") ||
						strings.Contains(errStrLower, "allocation mismatch") ||
						strings.Contains(errStrLower, "error 508"))

					if hint := workerErrorHint(sessErr); hint != "" {
						errStr += " | " + hint
					} else if strings.Contains(errStrLower, "rate limit") ||
						strings.Contains(errStrLower, "flood control") ||
						strings.Contains(errStrLower, "ip mismatch") ||
						strings.Contains(errStrLower, "error 29") {
						errStr += " (ошибка со стороны ВК)"
					}

					if strings.Contains(errStr, "хеш мёртв") ||
						strings.Contains(errStr, "FATAL_AUTH") {
						log.Printf("[ВОРКЕР #%d] Фатальная ошибка: %s", wid, errStr)
						return
					}

					attempt++
					if isTurnQuota {
						if staleCreds {
							log.Printf("[ВОРКЕР #%d] [TURN] Креды уже обновлены, повторяю на новых", wid)
							retry = workerRetryState{}
							continue
						}
						groupQuotaWorkers := 0
						if !accountMode {
							groupQuotaWorkers = quotaTracker.record(wid, credsSnapshot.User, credsSnapshot.Pass)
						}
						shouldRefreshQuota := retryPlan.refreshQuotaCreds || (!accountMode && groupQuotaWorkers >= 2)
						if shouldRefreshQuota {
							log.Printf("[ВОРКЕР #%d] [TURN] Квота relay исчерпана, обновляем TURN-креды: %s", wid, errStr)
							refreshCreds("TURN quota", credsSnapshot.User, credsSnapshot.Pass)
							if credsChanged(credsSnapshot.User, credsSnapshot.Pass) {
								retry = workerRetryState{}
								continue
							}
						} else {
							log.Printf("[ВОРКЕР #%d] [TURN] Квота relay исчерпана, повтор через %v: %s", wid, retryPlan.delay.Truncate(time.Second), errStr)
						}
					} else if turnAllocAttrMissing {
						if staleCreds {
							log.Printf("[ВОРКЕР #%d] [TURN] Креды уже обновлены, повторяю на новых", wid)
							retry = workerRetryState{}
							continue
						}
						log.Printf("[ВОРКЕР #%d] [TURN] Allocate вернул неполный ответ, обновляем TURN-креды и повторяем (попытка %d): %s", wid, attempt, errStr)
						refreshCreds("TURN Allocate attribute-not-found", credsSnapshot.User, credsSnapshot.Pass)
						if credsChanged(credsSnapshot.User, credsSnapshot.Pass) {
							retry = workerRetryState{}
							continue
						}
					} else if turnCredRefreshNeeded {
						if staleCreds {
							log.Printf("[ВОРКЕР #%d] [TURN] Креды уже обновлены, повторяю на новых", wid)
							retry = workerRetryState{}
							continue
						}
						log.Printf("[ВОРКЕР #%d] [TURN] Ошибка allocation/кредов, обновляем TURN-креды и повторяем (попытка %d): %s", wid, attempt, errStr)
						refreshCreds("TURN allocation error", credsSnapshot.User, credsSnapshot.Pass)
						if credsChanged(credsSnapshot.User, credsSnapshot.Pass) {
							retry = workerRetryState{}
							continue
						}
					} else {
						log.Printf("[ВОРКЕР #%d] Ошибка (попытка %d): %s", wid, attempt, errStr)
					}

					// Если ошибка STUN (credentials invalid), воркер не сможет переподключиться. Завершаем.
					isStunDeath := strings.Contains(errStrLower, "error 29") ||
						strings.Contains(errStrLower, "cannot create socket")

					if isStunDeath {
						log.Printf("[ВОРКЕР #%d] Невосстановимая TURN/STUN ошибка, завершение: %s", wid, errStr)
						return
					}
				}

				if ctx.Err() != nil {
					return
				}

				if sessErr == nil {
					retryPlan = retry.next(false, time.Since(sessionStarted), getVkAuthMode() == "account")
				}
				resetBackoff, waitErr := waitForWorkerRetry(ctx, netNotifier, startNetGen, retryPlan.delay)
				if waitErr != nil && ctx.Err() != nil {
					return
				}
				if resetBackoff {
					retry = workerRetryState{}
				}
			}
		}(wid, workerDelay)
	}

	wg.Wait()
	log.Printf("[ГРУППА #%d] Все воркеры группы завершились.", groupID)
}

type groupCredsFetcher func(ctx context.Context, hash string, streamID int) (string, string, []string, error)

// acquireInitialGroupCreds получает стартовые креды группы. При rate limit
// VK Teams (HTTP 429) ждёт окончания паузы (с учётом отмены ctx) и повторяет,
// чтобы работающие группы продолжали работу, а следующие группы в каскаде
// смогли подняться после снятия ограничения.
func acquireInitialGroupCreds(
	ctx context.Context,
	groupID int,
	hash string,
	credStreamID int,
	fetch groupCredsFetcher,
	lockoutRemaining func() time.Duration,
) (*Credentials, error) {
	for {
		user, pass, turnURLs, err := fetch(ctx, hash, credStreamID)
		if err == nil {
			return &Credentials{User: user, Pass: pass, TurnURLs: turnURLs, CacheStreamID: credStreamID}, nil
		}
		if ctx.Err() != nil || !errors.Is(err, errTeamsRateLimit) {
			return nil, err
		}
		wait := teamsRateLimitLockout
		if lockoutRemaining != nil {
			if left := lockoutRemaining(); left > 0 {
				wait = left + 250*time.Millisecond
			}
		}
		log.Printf("[ГРУППА #%d] Пауза VK Teams после rate limit (%v), повторю запрос кредов...", groupID, wait.Truncate(time.Second))
		select {
		case <-time.After(wait):
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
}

// waitForWorkerRetry waits for delay unless ctx cancels or netNotifier advances
// past startNetGen (including a NETWORK_CHANGED received before waiting, e.g.
// while refreshCreds was running). Returns resetBackoff=true when a network
// change preempted or interrupted the backoff wait.
func waitForWorkerRetry(
	ctx context.Context,
	netNotifier *networkNotifier,
	startNetGen uint64,
	delay time.Duration,
) (bool, error) {
	if ctx.Err() != nil {
		return false, ctx.Err()
	}
	if netNotifier != nil && netNotifier.Generation() != startNetGen {
		return true, nil
	}
	waitCtx, cancelWait, alreadyChanged := netNotifier.WatchSince(ctx, startNetGen)
	defer cancelWait()
	if alreadyChanged {
		return true, nil
	}
	waitErr := waitForRetry(waitCtx, delay)
	if ctx.Err() != nil {
		return false, ctx.Err()
	}
	if netNotifier != nil && netNotifier.Generation() != startNetGen {
		return true, nil
	}
	return false, waitErr
}

// ParseHashes — парсит строку хешей
func ParseHashes(raw string) []string {
	var result []string
	seen := make(map[string]struct{})
	for _, h := range strings.FieldsFunc(raw, func(r rune) bool {
		return r == ',' || r == ';' || r == '\n' || r == '\r' || r == '\t' || r == ' '
	}) {
		h = normalizeVKJoinHash(h)
		if h != "" {
			if _, exists := seen[h]; exists {
				continue
			}
			seen[h] = struct{}{}
			result = append(result, h)
		}
	}
	return result
}

func normalizeVKJoinHash(input string) string {
	s := strings.Trim(strings.TrimSpace(input), "<>\"'")
	if s == "" {
		return ""
	}

	lower := strings.ToLower(s)
	if idx := strings.Index(lower, "/call/join/"); idx >= 0 {
		s = s[idx+len("/call/join/"):]
	} else if strings.HasPrefix(lower, "http://") || strings.HasPrefix(lower, "https://") {
		return ""
	}

	if idx := strings.IndexAny(s, "?#/"); idx != -1 {
		s = s[:idx]
	}
	return strings.Trim(strings.TrimSpace(s), "/")
}

// configCoordinator гарантирует, что WG/RAW-конфиг запрашивается не более
// чем одним воркером одновременно и только до первой успешной доставки —
// по всем группам клиента, а не внутри одной группы. Воркеры, пришедшие пока
// запрос в полёте, ждут его исхода: при успехе сразу шлют AUTH, при ошибке
// или NOCONF следующий готовый воркер тут же перехватывает запрос конфига.
type configCoordinator struct {
	mu       sync.Mutex
	sent     bool
	inFlight bool
	doneCh   chan struct{}
}

// acquire дожидается завершения текущего запроса конфига (если он идёт):
//   - (true, nil)  — конфиг ещё не доставлен и слот наш (нужно вызвать finish);
//   - (false, nil) — конфиг уже доставлен, можно слать AUTH;
//   - (false, err) — контекст отменён во время ожидания.
func (c *configCoordinator) acquire(ctx context.Context) (bool, error) {
	for {
		c.mu.Lock()
		if c.sent {
			c.mu.Unlock()
			return false, nil
		}
		if !c.inFlight {
			c.inFlight = true
			c.doneCh = make(chan struct{})
			c.mu.Unlock()
			return true, nil
		}
		waitCh := c.doneCh
		c.mu.Unlock()

		select {
		case <-waitCh:
		case <-ctx.Done():
			return false, ctx.Err()
		}
	}
}

// finish фиксирует исход попытки и будит ожидающих воркеров.
func (c *configCoordinator) finish(delivered bool) {
	c.mu.Lock()
	if delivered {
		c.sent = true
	}
	c.inFlight = false
	if c.doneCh != nil {
		close(c.doneCh)
		c.doneCh = nil
	}
	c.mu.Unlock()
}

// TurnParams — конфигурация TURN
type TurnParams struct {
	Host     string
	Port     string
	Hashes   []string
	WrapKey  []byte // Password-derived WRAP key (32 bytes), nil = disabled
	ObfsMode string // "audio" or "video" — RTP masking mode
	// NoDTLS: пропустить DTLS и идти RTP-obfs AEAD напрямую поверх TURN relay.
	// Требует сервер, который умеет принимать прямые (без DTLS) сессии на
	// отдельном порту/слушателе — см. server/main.go -listen-direct.
	NoDTLS bool
	// RawMode: raw-IP без WireGuard (см. server/main.go -listen-raw, handleConnRaw).
	// Подразумевает NoDTLS — сервер на -listen-raw DTLS не понимает.
	RawMode bool
	// TCPTransport: соединяться с TURN-relay по TCP вместо UDP (см.
	// dialTURNConn в session.go). На некоторых сетях (замечено на
	// Ростелекоме) UDP до TURN душится/дропается провайдером агрессивнее,
	// чем TCP на тот же relay — этот флаг обходит именно это.
	TCPTransport bool
	// cfgCoord — общий для всех групп координатор запроса конфига; nil —
	// у каждой группы свой (прямые вызовы WorkerGroup, тесты).
	cfgCoord *configCoordinator
}

// Credentials — учетные данные TURN
type Credentials struct {
	User          string
	Pass          string
	TurnURLs      []string
	CacheStreamID int
}
