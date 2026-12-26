package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"

	"wg-turn-client/wdttcore/transport"
)

// Мост между ядром транспорта и приложением. Приложение запускает клиент
// отдельным процессом, поэтому запросы идут строками в stdout, а ответы — в stdin:
//
//	CAPTCHA_SOLVE|<id>|<mode>|<redirectUri>|<sessionToken>  → CAPTCHA_RESULT|<id>|<токен или error:…>
//	VK_AUTH_REQUIRED|<ссылка>                               → TURN_CREDS|<ссылка>|<base64 JSON> или TURN_CREDS|error:…
//	VK_ANON_DISABLED|                                       (без ответа)
type appBridge struct {
	out io.Writer

	mu       sync.Mutex
	seq      uint64
	captchas map[string]chan string
	accounts map[string]chan accountReply

	anonDisabled sync.Once
}

type accountReply struct {
	creds turnCredsPayload
	err   error
}

type turnCredsPayload struct {
	User string   `json:"u"`
	Pass string   `json:"p"`
	URLs []string `json:"urls"`
}

func (p turnCredsPayload) complete() bool { return p.User != "" && p.Pass != "" && len(p.URLs) > 0 }

func newAppBridge(out io.Writer) *appBridge {
	return &appBridge{out: out, captchas: map[string]chan string{}, accounts: map[string]chan accountReply{}}
}

type backgroundKey struct{}

// inBackground помечает фоновую проверку: она не имеет права показывать
// пользователю окна.
func inBackground(ctx context.Context) context.Context {
	return context.WithValue(ctx, backgroundKey{}, true)
}

// solveCaptcha просит приложение решить капчу в WebView.
func (b *appBridge) solveCaptcha(ctx context.Context, req transport.CaptchaRequest) (string, error) {
	if ctx.Value(backgroundKey{}) != nil {
		return "", errors.New("captcha needs an explicit connection attempt")
	}
	reply := make(chan string, 1)
	b.mu.Lock()
	b.seq++
	id := strconv.FormatUint(b.seq, 10)
	b.captchas[id] = reply
	b.mu.Unlock()
	defer func() {
		b.mu.Lock()
		delete(b.captchas, id)
		b.mu.Unlock()
	}()

	fmt.Fprintf(b.out, "CAPTCHA_SOLVE|%s|%s|%s|%s\n", id, req.Mode, req.RedirectURI, req.SessionToken)
	select {
	case result := <-reply:
		lower := strings.ToLower(result)
		switch {
		case lower == "error:timeout":
			return "", context.DeadlineExceeded
		case strings.HasPrefix(lower, "error:"):
			return "", errors.New(result)
		}
		return result, nil
	case <-ctx.Done():
		return "", ctx.Err()
	}
}

// captchaResult принимает ответ «<id>|<результат>». Ответ без номера или на
// уже завершённый запрос отбрасывается: токен относится к другой капче.
func (b *appBridge) captchaResult(payload string) {
	id, result, _ := strings.Cut(strings.TrimSpace(payload), "|")
	b.mu.Lock()
	reply := b.captchas[id]
	delete(b.captchas, id)
	b.mu.Unlock()
	if reply == nil {
		log.Printf("[КАПЧА] WBV: пропущен устаревший ответ")
		return
	}
	reply <- strings.TrimSpace(result)
	log.Printf("[КАПЧА] Результат от Kotlin получен (req=%s)", id)
}

// accountCreds просит приложение получить TURN-креды звонка через аккаунт VK.
func (b *appBridge) accountCreds(ctx context.Context, link string) (string, string, []string, error) {
	reply := make(chan accountReply, 1)
	b.mu.Lock()
	b.accounts[link] = reply
	b.mu.Unlock()
	defer func() {
		b.mu.Lock()
		if b.accounts[link] == reply {
			delete(b.accounts, link)
		}
		b.mu.Unlock()
	}()

	fmt.Fprintf(b.out, "VK_AUTH_REQUIRED|%s\n", link)
	select {
	case r := <-reply:
		return r.creds.User, r.creds.Pass, r.creds.URLs, r.err
	case <-ctx.Done():
		return "", "", nil, ctx.Err()
	}
}

// turnCreds принимает ответ на VK_AUTH_REQUIRED. В отказе ссылки нет, поэтому он
// относится ко всем ожидающим; ядро и так спрашивает по одной ссылке за раз.
func (b *appBridge) turnCreds(payload string) {
	if strings.HasPrefix(payload, "error:") {
		b.mu.Lock()
		defer b.mu.Unlock()
		for link, reply := range b.accounts {
			delete(b.accounts, link)
			reply <- accountReply{err: transport.ErrVkAccountAuthCancelled}
		}
		return
	}
	link, encoded, ok := strings.Cut(payload, "|")
	link = strings.TrimSpace(link)
	raw, err := base64.StdEncoding.DecodeString(encoded)
	var creds turnCredsPayload
	if !ok || err != nil || json.Unmarshal(raw, &creds) != nil || !creds.complete() {
		log.Printf("[VK Auth] TURN_CREDS отклонён: неполные или повреждённые данные")
		return
	}
	b.mu.Lock()
	reply := b.accounts[link]
	delete(b.accounts, link)
	b.mu.Unlock()
	if reply == nil {
		// Запрос уже не ждут, но креды свежие: пригодятся следующему.
		transport.InjectTurnCreds(link, creds.User, creds.Pass, creds.URLs)
		return
	}
	reply <- accountReply{creds: creds}
}

func (b *appBridge) onEvent(e transport.Event) {
	if e.Name == "vk_anon_disabled" {
		b.anonDisabled.Do(func() { fmt.Fprintln(b.out, "VK_ANON_DISABLED|") })
	}
}

// loadVkCredsFile загружает TURN-креды, полученные приложением до запуска клиента.
func loadVkCredsFile(path string) error {
	path = strings.TrimSpace(path)
	if path == "" {
		return nil
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	var file struct {
		Hashes map[string]turnCredsPayload `json:"hashes"`
	}
	if json.Unmarshal(raw, &file) != nil {
		return errors.New("файл кредов повреждён") // текст ошибки JSON мог бы процитировать содержимое
	}
	for link, p := range file.Hashes {
		// Ядро ищет креды по нормализованной ссылке.
		for _, hash := range transport.ParseHashes(link) {
			transport.InjectTurnCreds(hash, p.User, p.Pass, p.URLs)
		}
	}
	log.Printf("[VK Auth] Loaded %d account TURN credential set(s) from file", len(file.Hashes))
	return nil
}

// appTokenStore хранит креды VK Teams в файле, который выбрало приложение (у
// туннеля и пинга они разные), а профиль браузера — в рабочей папке, откуда его
// читает и приложение.
type appTokenStore struct {
	teamsFile string // пусто — на диск не пишем
}

func (s appTokenStore) locate(name string) (transport.DirTokenStore, string, bool) {
	if name != transport.TokenTeamsCreds {
		return ".", name, true
	}
	return transport.DirTokenStore(filepath.Dir(s.teamsFile)), filepath.Base(s.teamsFile), s.teamsFile != ""
}

func (s appTokenStore) Load(name string) ([]byte, error) {
	dir, file, ok := s.locate(name)
	if !ok {
		return nil, os.ErrNotExist
	}
	return dir.Load(file)
}

func (s appTokenStore) Save(name string, data []byte) error {
	dir, file, ok := s.locate(name)
	if !ok {
		return nil
	}
	return dir.Save(file, data)
}

// lookupIP разрешает имена цепочкой DNS из dns_chain.go (setupGlobalResolver).
func lookupIP(ctx context.Context, host string) ([]net.IP, error) {
	addrs, err := net.DefaultResolver.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	ips := make([]net.IP, len(addrs))
	for i, a := range addrs {
		ips[i] = a.IP
	}
	return ips, nil
}

// platformHooks собирает хуки ядра; bridge == nil — без приложения на другом
// конце, то есть без окон капчи и входа.
func platformHooks(bridge *appBridge, teamsFile string) transport.PlatformHooks {
	h := transport.PlatformHooks{
		LookupIP:   lookupIP,
		TokenStore: appTokenStore{teamsFile: teamsFile},
		Logger:     log.Printf,
	}
	if name := protectorName(); name != "" {
		h.ProtectFD = func(fd int) error { return protectTransportFD(name, fd) }
	}
	if bridge != nil {
		h.CaptchaSolver = bridge.solveCaptcha
		h.AccountCreds = bridge.accountCreds
		h.OnEvent = bridge.onEvent
	}
	return h
}
