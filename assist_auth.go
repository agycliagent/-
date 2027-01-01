package main

import (
	"bytes"
	"crypto/ed25519"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"
)

// The controller keeps its private key. A fresh session ID invalidates all
// previously signed requests on restart. Only the fixed POST /mcp route can
// reach the dedicated assistance tools. Ordinary bearer auth is not accepted.
type controllerAuth struct {
	key     ed25519.PublicKey
	session string
	mu      sync.Mutex
	seen    map[string]int64
}

func newControllerAuth(public string) (*controllerAuth, error) {
	raw, err := hex.DecodeString(public)
	if err != nil || len(raw) != ed25519.PublicKeySize || bytes.Equal(raw, make([]byte, ed25519.PublicKeySize)) {
		return nil, errors.New("需要控制端的 Ed25519 公钥（64 个十六进制字符）")
	}
	return &controllerAuth{key: ed25519.PublicKey(raw), session: randomHex(24), seen: make(map[string]int64)}, nil
}

func (a *controllerAuth) verify(header string, body []byte, now int64) bool {
	if len(header) > 200 {
		return false
	}
	parts := strings.Split(header, ".")
	if len(parts) != 3 {
		return false
	}
	stamp, nonce, sig := parts[0], parts[1], parts[2]
	t, err := strconv.ParseInt(stamp, 10, 64)
	if err != nil || t < now-60 || t > now+60 || len(nonce) != 32 {
		return false
	}
	if _, err = hex.DecodeString(nonce); err != nil {
		return false
	}
	signature, err := hex.DecodeString(sig)
	if err != nil || len(signature) != ed25519.SignatureSize {
		return false
	}
	prefix := "android-assist-v1\nPOST\n/mcp\n" + a.session + "\n" + stamp + "\n" + nonce + "\n"
	if !ed25519.Verify(a.key, append([]byte(prefix), body...), signature) {
		return false
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	for k, expiry := range a.seen {
		if now > expiry {
			delete(a.seen, k)
		}
	}
	if _, used := a.seen[nonce]; used || len(a.seen) >= 2048 {
		return false
	}
	a.seen[nonce] = t + 60
	return true
}

func (a *controllerAuth) protect(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if r.URL.RawQuery != "" || r.URL.RawPath != "" || len(r.Header.Values("Origin")) > 0 {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		// This public nonce grants no access. No phone info is disclosed.
		if r.URL.Path == "/session" && r.Method == "GET" {
			w.Header().Set("Content-Type", "text/plain")
			_, _ = io.WriteString(w, a.session+"."+strconv.FormatInt(time.Now().Unix(), 10))
			return
		}
		if r.URL.Path != "/mcp" {
			http.NotFound(w, r)
			return
		}
		if r.Method != "POST" {
			w.Header().Set("Allow", "POST")
			http.Error(w, "POST required", 405)
			return
		}
		if len(r.Header.Values("X-Controller-Proof")) != 1 {
			http.Error(w, "controller proof required", 401)
			return
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 32<<10))
		if err != nil {
			http.Error(w, "invalid body", 413)
			return
		}
		if !a.verify(r.Header.Get("X-Controller-Proof"), body, time.Now().Unix()) {
			http.Error(w, "invalid or expired controller proof", 401)
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(body))
		next.ServeHTTP(w, r)
	})
}
