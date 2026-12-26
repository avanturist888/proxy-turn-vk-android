package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"wg-turn-client/wdttcore/remoteconfig"
)

type remoteConfigFixture struct {
	t    *testing.T
	pub  ed25519.PublicKey
	priv ed25519.PrivateKey
	dir  string
	now  time.Time
}

func newRemoteConfigFixture(t *testing.T) *remoteConfigFixture {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return &remoteConfigFixture{t: t, pub: pub, priv: priv, dir: t.TempDir(), now: time.Now().Truncate(time.Second)}
}

func (f *remoteConfigFixture) bundle(seq uint64) *remoteconfig.Bundle {
	return &remoteconfig.Bundle{
		SchemaVersion: remoteconfig.SchemaVersion, Seq: seq, IssuedAt: f.now.Add(-time.Minute), ExpiresAt: f.now.Add(time.Hour),
		Entries: []remoteconfig.EntryConfig{
			{ID: "spare", Host: "spare.example", Ports: []int{3478}, Priority: 2, SecretRef: "spare-pass"},
			{ID: "main", Name: "Main", Host: "main.example", Ports: []int{56000}, Priority: 1, SecretRef: "main-pass"},
		},
		VKHashes: []string{"call-1", "call-2"},
	}
}

func (f *remoteConfigFixture) sign(b *remoteconfig.Bundle, key ed25519.PrivateKey) string {
	f.t.Helper()
	raw, err := remoteconfig.Sign(b, key)
	if err != nil {
		f.t.Fatal(err)
	}
	return string(raw)
}

func (f *remoteConfigFixture) command() *remoteConfigCommand {
	return &remoteConfigCommand{
		apply: "-", keys: base64.StdEncoding.EncodeToString(f.pub), state: filepath.Join(f.dir, "state.json"),
		now: func() time.Time { return f.now },
	}
}

func (f *remoteConfigFixture) run(c *remoteConfigCommand, raw string) (remoteConfigResult, string, int) {
	f.t.Helper()
	var out bytes.Buffer
	code := c.run(strings.NewReader(raw), &out)
	var r remoteConfigResult
	if err := json.Unmarshal(out.Bytes(), &r); err != nil || strings.Count(out.String(), "\n") != 1 {
		f.t.Fatalf("вывод — не одна строка JSON: %q", out.String())
	}
	return r, out.String(), code
}

func TestRemoteConfigApplyRoundTrip(t *testing.T) {
	f := newRemoteConfigFixture(t)
	device, err := remoteconfig.NewDeviceKey()
	if err != nil {
		t.Fatal(err)
	}
	b := f.bundle(5)
	if err := b.SealSecrets(device.Public, map[string]string{"main-pass": "rotated-secret"}); err != nil {
		t.Fatal(err)
	}
	raw := f.sign(b, f.priv)

	c := f.command()
	c.secrets = filepath.Join(f.dir, "secrets.json")
	c.deviceKey = filepath.Join(f.dir, "device.key")
	writeFile(t, c.secrets, `{"main-pass":"old-secret","unrelated":"keep-secret"}`)
	writeFile(t, c.deviceKey, base64.StdEncoding.EncodeToString(device.Private[:]))

	r, out, code := f.run(c, raw)
	if code != 0 || r.Status != "ok" || r.Seq != 5 || len(r.VKHashes) != 2 || !r.SecretsUpdated {
		t.Fatalf("code=%d %s", code, out)
	}
	if len(r.Entries) != 2 || r.Entries[0].ID != "main" || r.Entries[1].ID != "spare" {
		t.Fatalf("входы не по приоритету: %s", out)
	}
	if len(r.MissingSecrets) != 1 || r.MissingSecrets[0] != "spare-pass" {
		t.Fatalf("недостающие секреты: %v", r.MissingSecrets)
	}
	if strings.Contains(out, "secret\"") || strings.Contains(out, "rotated") || strings.Contains(out, "keep-secret") {
		t.Fatalf("секрет в выводе: %s", out)
	}
	var secrets map[string]string
	data, _ := os.ReadFile(c.secrets)
	if err := json.Unmarshal(data, &secrets); err != nil || secrets["main-pass"] != "rotated-secret" || secrets["unrelated"] != "keep-secret" {
		t.Fatalf("секреты устройства: %v %v", secrets, err)
	}

	// Повтор того же конфига — не откат: приложение могло не дописать профили.
	if r, out, code := f.run(c, raw); code != 0 || r.Status != "unchanged" || len(r.Entries) != 2 {
		t.Fatalf("повтор: %s", out)
	}
}

func TestRemoteConfigRejections(t *testing.T) {
	f := newRemoteConfigFixture(t)
	if _, out, code := f.run(f.command(), f.sign(f.bundle(5), f.priv)); code != 0 {
		t.Fatal(out)
	}
	_, otherPriv, _ := ed25519.GenerateKey(rand.Reader)
	good := f.sign(f.bundle(6), f.priv)
	var env remoteconfig.SignedEnvelope
	if err := json.Unmarshal([]byte(good), &env); err != nil {
		t.Fatal(err)
	}
	payload, _ := base64.StdEncoding.DecodeString(env.Payload)
	env.Payload = base64.StdEncoding.EncodeToString(bytes.Replace(payload, []byte("main.example"), []byte("evil.example"), 1))
	tampered, _ := json.Marshal(env)
	expired := f.bundle(6)
	expired.IssuedAt, expired.ExpiresAt = f.now.Add(-2*time.Hour), f.now.Add(-time.Hour)
	changed := f.bundle(5)
	changed.VKHashes = []string{"other"}

	for name, c := range map[string]struct{ raw, code string }{
		"откат": {f.sign(f.bundle(4), f.priv), "rollback"},
		"тот же номер, другое содержимое": {f.sign(changed, f.priv), "rollback"},
		"чужой ключ": {f.sign(f.bundle(6), otherPriv), "unknown_key"},
		"подмена":    {string(tampered), "bad_signature"},
		"просрочен":  {f.sign(expired, f.priv), "expired"},
		"мусор":      {"<html>", "malformed"},
	} {
		if r, out, code := f.run(f.command(), c.raw); code == 0 || r.Status != "error" || r.Code != c.code || len(r.Entries) != 0 {
			t.Errorf("%s: %s", name, out)
		}
	}
	// Отказы не сдвинули принятый номер, а verify ничего не сохраняет.
	verify := f.command()
	verify.verify, verify.apply = "-", ""
	for range 2 {
		if r, out, code := f.run(verify, good); code != 0 || r.Status != "ok" {
			t.Fatalf("verify: %s", out)
		}
	}
	verify.state, verify.lastSeq = "", 6
	if r, out, _ := f.run(verify, good); r.Code != "rollback" {
		t.Fatalf("last-seq не учтён: %s", out)
	}
	if r, out, code := f.run(f.command(), good); code != 0 || r.Seq != 6 {
		t.Fatalf("годный конфиг после отказов: %s", out)
	}
}

func TestRemoteConfigUsage(t *testing.T) {
	f := newRemoteConfigFixture(t)
	raw := f.sign(f.bundle(1), f.priv)
	c := f.command()
	c.keys = hex.EncodeToString(f.pub)
	if _, out, code := f.run(c, raw); code != 0 {
		t.Fatalf("ключ в hex: %s", out)
	}
	for _, edit := range []func(*remoteConfigCommand){
		func(c *remoteConfigCommand) { c.keys = "" },
		func(c *remoteConfigCommand) { c.keys = "короткий" },
		func(c *remoteConfigCommand) { c.state = "" },
	} {
		c := f.command()
		edit(c)
		if r, out, code := f.run(c, raw); code == 0 || r.Code != "usage" {
			t.Errorf("%s", out)
		}
	}
	c = f.command()
	c.apply = filepath.Join(f.dir, "missing-file")
	if r, out, _ := f.run(c, ""); r.Code != "io" || strings.Contains(out, "missing-file") {
		t.Fatalf("%s", out)
	}
	writeFile(t, c.state, "{")
	if r, out, _ := f.run(f.command(), raw); r.Code != "state_corrupt" {
		t.Fatalf("%s", out)
	}
}

func writeFile(t *testing.T, path, body string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(body), 0600); err != nil {
		t.Fatal(err)
	}
}
