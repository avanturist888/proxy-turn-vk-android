package main

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"time"

	"wg-turn-client/wdttcore/remoteconfig"
	"wg-turn-client/wdttcore/transport"
)

// embeddedRemoteConfigKeys — доверенные ключи сборки, в том же виде, что и
// -remote-config-keys. Задаются через -ldflags "-X main.embeddedRemoteConfigKeys=…".
var embeddedRemoteConfigKeys string

// remoteConfigCommand — проверка (verify) или принятие (apply) подписанного
// конфига. Итог — одна строка JSON; значений секретов в ней нет.
type remoteConfigCommand struct {
	verify    string
	apply     string
	keys      string
	state     string
	lastSeq   uint64
	secrets   string
	deviceKey string

	now func() time.Time // подменяется в тестах
}

func registerRemoteConfigFlags() *remoteConfigCommand {
	c := &remoteConfigCommand{}
	flag.StringVar(&c.verify, "remote-config-verify", "", "проверить подписанный конфиг из файла (- — stdin), ничего не сохраняя")
	flag.StringVar(&c.apply, "remote-config-apply", "", "проверить конфиг и запомнить его как принятый (нужен -remote-config-state)")
	flag.StringVar(&c.keys, "remote-config-keys", "", "доверенные ключи Ed25519 через запятую (base64 или hex)")
	flag.StringVar(&c.state, "remote-config-state", "", "файл последнего принятого конфига")
	flag.Uint64Var(&c.lastSeq, "remote-config-last-seq", 0, "отклонять конфиги с номером не больше этого")
	flag.StringVar(&c.secrets, "remote-config-secrets", "", "JSON {имя: значение} с секретами устройства; новые значения из конфига записываются сюда же")
	flag.StringVar(&c.deviceKey, "remote-config-device-key", "", "файл с приватным ключом устройства X25519 (base64)")
	return c
}

func (c *remoteConfigCommand) requested() bool { return c.verify != "" || c.apply != "" }

type remoteConfigResult struct {
	Status string `json:"status"` // ok, unchanged (этот же конфиг уже принят), error
	Code   string `json:"code,omitempty"`
	Error  string `json:"error,omitempty"`

	Seq              uint64                               `json:"seq,omitempty"`
	IssuedAt         string                               `json:"issued_at,omitempty"`
	ExpiresAt        string                               `json:"expires_at,omitempty"`
	Entries          []remoteconfig.EntryConfig           `json:"entries,omitempty"`
	VKHashes         []string                             `json:"vk_hashes,omitempty"`
	FallbackCarriers []remoteconfig.FallbackCarrierConfig `json:"fallback_carriers,omitempty"`
	MissingSecrets   []string                             `json:"missing_secrets,omitempty"`
	SecretsUpdated   bool                                 `json:"secrets_updated,omitempty"`
}

func (c *remoteConfigCommand) run(in io.Reader, out io.Writer) int {
	result, err := c.execute(in)
	if err != nil {
		code, text := remoteConfigError(err)
		result = &remoteConfigResult{Status: "error", Code: code, Error: text}
	}
	if printJSON(out, result) != nil || err != nil {
		return 1
	}
	return 0
}

func (c *remoteConfigCommand) execute(in io.Reader) (*remoteConfigResult, error) {
	keys := c.keys
	if keys == "" {
		keys = embeddedRemoteConfigKeys
	}
	verifier, err := newRemoteConfigVerifier(keys)
	if err != nil {
		return nil, err
	}
	verifier.Now = c.now
	source := c.verify
	if c.apply != "" {
		source = c.apply
		if c.state == "" {
			return nil, usageError("для принятия конфига нужен -remote-config-state")
		}
	}
	raw, err := readRemoteConfig(source, in)
	if err != nil {
		return nil, err
	}

	// Всё, что может не получиться, — до принятия: иначе номер был бы израсходован,
	// а конфиг не применён.
	var current *remoteconfig.Bundle
	var store *remoteconfig.Store
	if c.state != "" {
		store = remoteconfig.NewStore(c.state, verifier)
		if current, _, err = store.Current(); err != nil {
			return nil, err
		}
	}
	bundle, err := verifier.Verify(raw, 0)
	if err != nil {
		return nil, err
	}
	// Повтор уже принятого конфига — не откат: приложение могло не успеть
	// записать профили.
	unchanged := current != nil && reflect.DeepEqual(current, bundle)
	if !unchanged {
		last := c.lastSeq
		if current != nil {
			last = max(last, current.Seq)
		}
		if _, err := verifier.Verify(raw, last); err != nil {
			return nil, err
		}
	}
	local, device, err := c.loadSecrets()
	if err != nil {
		return nil, err
	}
	secrets, missing, err := bundle.ResolveSecrets(local, device)
	if err != nil {
		return nil, err
	}
	result := &remoteConfigResult{
		Status: "ok", Seq: bundle.Seq,
		IssuedAt: bundle.IssuedAt.UTC().Format(time.RFC3339), ExpiresAt: bundle.ExpiresAt.UTC().Format(time.RFC3339),
		Entries: slices.Clone(bundle.Entries), VKHashes: bundle.VKHashes, FallbackCarriers: bundle.FallbackCarriers,
	}
	slices.SortStableFunc(result.Entries, func(a, b remoteconfig.EntryConfig) int { return a.Priority - b.Priority })
	if unchanged {
		result.Status = "unchanged"
	}
	if c.secrets != "" || device != nil {
		result.MissingSecrets = missing
	}
	if c.apply == "" {
		return result, nil
	}
	if !unchanged {
		if _, err := store.Apply(raw); err != nil {
			return nil, err
		}
	}
	if c.secrets != "" {
		// Присланное дополняет и обновляет локальное; лишнее не удаляется.
		merged := maps.Clone(local)
		maps.Copy(merged, secrets)
		if !maps.Equal(merged, local) {
			data, err := json.Marshal(merged)
			if err != nil {
				return nil, err
			}
			if err := transport.DirTokenStore(filepath.Dir(c.secrets)).Save(filepath.Base(c.secrets), data); err != nil {
				return nil, err
			}
			result.SecretsUpdated = true
		}
	}
	return result, nil
}

func (c *remoteConfigCommand) loadSecrets() (map[string]string, *remoteconfig.DeviceKey, error) {
	local := map[string]string{}
	if c.secrets != "" {
		raw, err := os.ReadFile(c.secrets)
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return nil, nil, err
		}
		if err == nil && (json.Unmarshal(raw, &local) != nil || local == nil) {
			return nil, nil, usageError("файл секретов повреждён")
		}
	}
	if c.deviceKey == "" {
		return local, nil, nil
	}
	raw, err := os.ReadFile(c.deviceKey)
	if err != nil {
		return nil, nil, err
	}
	private, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(raw)))
	if err != nil {
		return nil, nil, usageError("ключ устройства повреждён")
	}
	device, err := remoteconfig.DeviceKeyFromPrivate(private)
	if err != nil {
		return nil, nil, usageError("ключ устройства повреждён")
	}
	return local, device, nil
}

func readRemoteConfig(source string, in io.Reader) ([]byte, error) {
	if source != "-" {
		f, err := os.Open(source)
		if err != nil {
			return nil, err
		}
		defer f.Close()
		in = f
	}
	return io.ReadAll(io.LimitReader(in, 4<<20)) // точный предел проверяет ядро
}

func newRemoteConfigVerifier(raw string) (*remoteconfig.Verifier, error) {
	var keys []ed25519.PublicKey
	for _, part := range splitList(raw) {
		key, err := hex.DecodeString(part)
		if err != nil {
			key, err = base64.StdEncoding.DecodeString(part)
		}
		if err != nil || len(key) != ed25519.PublicKeySize {
			return nil, usageError("доверенный ключ — 32 байта Ed25519 в base64 или hex")
		}
		keys = append(keys, key)
	}
	if len(keys) == 0 {
		return nil, usageError("не задан доверенный ключ")
	}
	return remoteconfig.NewVerifier(keys...)
}

type usageError string

func (e usageError) Error() string { return string(e) }

// remoteConfigError — код для приложения и текст без содержимого файлов и путей.
func remoteConfigError(err error) (code, text string) {
	for _, known := range []struct {
		err  error
		code string
	}{
		{remoteconfig.ErrStateCorrupt, "state_corrupt"},
		{remoteconfig.ErrBadSignature, "bad_signature"},
		{remoteconfig.ErrUnknownKey, "unknown_key"},
		{remoteconfig.ErrExpired, "expired"},
		{remoteconfig.ErrFromFuture, "from_future"},
		{remoteconfig.ErrRollback, "rollback"},
		{remoteconfig.ErrSchema, "schema"},
		{remoteconfig.ErrPlainSecret, "plain_secret"},
		{remoteconfig.ErrMalformed, "malformed"},
	} {
		if errors.Is(err, known.err) {
			return known.code, known.err.Error()
		}
	}
	var usage usageError
	if errors.As(err, &usage) {
		return "usage", usage.Error()
	}
	var path *fs.PathError
	if errors.As(err, &path) {
		return "io", fmt.Sprintf("файл недоступен: %v", path.Err)
	}
	return "io", "не удалось прочитать или сохранить файл"
}
