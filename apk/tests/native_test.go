//go:build phoneapk

// Run on Linux by copying this test, apk/native.go and assist_auth.go to one
// scratch directory and passing the three file paths to go test -race.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/jsonrpc"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// A signed request started on the old connection must not verify a new one
// even when its successful SDK response arrives after reconnection.
func TestLateControllerResponse(t *testing.T) {
	var buf bytes.Buffer
	p := phone{out: json.NewEncoder(&buf)}
	ctx := t.Context()
	if err := p.resetLink(ctx); err != nil {
		t.Fatal(err)
	}
	if err := p.online("https://test.invalid", "fixture"); err != nil {
		t.Fatal(err)
	}
	old := context.WithValue(ctx, lifetimeKey{}, requestLifetime{ctx, p.link})
	id, err := jsonrpc.MakeID("fixture")
	if err != nil {
		t.Fatal(err)
	}
	list := &mcp.ListToolsRequest{ID: id}
	finish := p.watchController(func(context.Context, string, mcp.Request) (mcp.Result, error) {
		return &mcp.ListToolsResult{}, nil
	})
	if err := p.resetLink(ctx); err != nil {
		t.Fatal(err)
	}
	if err := p.online("https://test.invalid", "fixture"); err != nil {
		t.Fatal(err)
	}
	if _, err := finish(old, "tools/list", list); err != nil || strings.Contains(buf.String(), "verified") {
		t.Fatalf("stale response marked the new connection verified, err=%v", err)
	}
	current := context.WithValue(ctx, lifetimeKey{}, requestLifetime{ctx, p.link})
	for range 2 {
		if _, err := finish(current, "tools/list", list); err != nil {
			t.Fatal(err)
		}
	}
	if strings.Count(buf.String(), "verified") != 1 {
		t.Fatal("expected exactly one verified event")
	}
}

// Shorten only the deadline passed to this attempt. The production timeout
// and executable path remain fixed and no test override is shipped.
func TestStartupDeadlineAndCleanup(t *testing.T) {
	var buf bytes.Buffer
	p := phone{out: json.NewEncoder(&buf)}
	dir := t.TempDir()
	t.Setenv("TEST_HELPER_DIR", dir)
	helper := filepath.Join(dir, "fake")
	script := "#!/bin/sh\necho $$ > \"$TEST_HELPER_DIR/pid\"\nexec /bin/sleep 10\n"
	if err := os.WriteFile(helper, []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	retry, err := p.tunnelAttempt(t.Context(), start.Add(250*time.Millisecond), "127.0.0.1:1", helper, "unused", "fixture")
	if retry || err == nil || !strings.Contains(err.Error(), "超时") || time.Since(start) > 2*time.Second {
		t.Fatalf("timeout took %s, retry=%v err=%v", time.Since(start), retry, err)
	}
	line, err := os.ReadFile(filepath.Join(dir, "pid"))
	if err != nil {
		t.Fatal(err)
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(line)))
	if err != nil || pid < 1 {
		t.Fatal("invalid helper pid")
	}
	if !errors.Is(syscall.Kill(pid, 0), syscall.ESRCH) {
		t.Fatal("child survived startup timeout")
	}
}
