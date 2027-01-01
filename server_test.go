package main

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestValidate(t *testing.T) {
	for _, cmd := range []string{"", " \t", "bad\x00input", strings.Repeat("x", maxCommand+1)} {
		if _, err := (commandInput{Command: cmd}).validate(); err == nil {
			t.Fatalf("accepted %q", cmd[:min(5, len(cmd))])
		}
	}
	for _, seconds := range []int{-1, 0, 61} {
		if _, err := (commandInput{Command: "id", Timeout: &seconds}).validate(); err == nil {
			t.Fatal(seconds)
		}
	}
	if d, err := (commandInput{Command: "id"}).validate(); err != nil || d != 15*time.Second {
		t.Fatal(d, err)
	}
}

func TestLocalShell(t *testing.T) {
	// Replace only the Android interpreter, keeping the real execution path.
	t.Setenv("MCP_TEST_PRIVATE", "must not escape")
	t.Setenv("LD_LIBRARY_PATH", "not-for-native")
	b := newBridge("")
	b.nativeShell = "/bin/sh"
	r, err := b.execute(t.Context(), "android_shell", commandInput{Command: `printf '%s' "$PATH/$MCP_TEST_PRIVATE/$LD_LIBRARY_PATH"; printf '错误' >&2; exit 13`})
	if err != nil || r.Stdout != systemPath+"//" || r.Stderr != "错误" || r.ExitCode != 13 || !r.failed() {
		t.Fatal(r, err)
	}
}

func TestFakeSU(t *testing.T) {
	b := newBridge("")
	b.su = filepath.Join(t.TempDir(), "su")
	// Never resolve or execute the host's real su.
	if err := os.WriteFile(b.su, []byte("#!/bin/sh\nprintf '%s|%s' \"$1\" \"$2\""), 0700); err != nil {
		t.Fatal(err)
	}
	cmd := "printf 'a b' && id"
	r, err := b.execute(t.Context(), "root_shell", commandInput{Command: cmd})
	if err != nil || r.failed() || r.Stdout != "-c|"+cmd {
		t.Fatal(r, err)
	}
}

func TestLocalToolVisibility(t *testing.T) {
	for _, tc := range []struct {
		o     options
		names string
	}{
		{options{mode: "local"}, "android_shell"},
		{options{mode: "both", su: true}, "adb_devices adb_shell android_shell root_shell"},
		{options{mode: "adb"}, "adb_devices adb_shell"},
	} {
		t.Run(tc.names, func(t *testing.T) {
			ctx := t.Context()
			s, client := mcp.NewInMemoryTransports()
			b := newBridge("")
			b.nativeShell = "/bin/sh"
			ss, err := newServer(tc.o, b).Connect(ctx, s, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer ss.Close()
			cs, err := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil).Connect(ctx, client, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer cs.Close()
			list, err := cs.ListTools(ctx, nil)
			if err != nil {
				t.Fatal(err)
			}
			names := []string{}
			for _, tool := range list.Tools {
				names = append(names, tool.Name)
			}
			if strings.Join(names, " ") != tc.names {
				t.Fatal(names)
			}
			if tc.o.local() {
				r, err := cs.CallTool(ctx, &mcp.CallToolParams{Name: "android_shell", Arguments: map[string]any{"command": "printf '中文测试'"}})
				if err != nil || r.IsError || !strings.Contains(r.Content[0].(*mcp.TextContent).Text, "中文测试") {
					t.Fatal(r, err)
				}
			}
		})
	}
}

func TestTransportCancellation(t *testing.T) {
	transport, closeConnection := context.WithCancel(t.Context())
	defer closeConnection()
	ctx, cancel := toolContext(context.WithoutCancel(keepLifetime(transport)))
	defer cancel()
	closeConnection()
	select {
	case <-ctx.Done():
	case <-time.After(time.Second):
		t.Fatal("lost cancellation")
	}
}

func TestPromptEscapesControlCharacters(t *testing.T) {
	ch := make(chan string, 1)
	ch <- "deny"
	var w bytes.Buffer
	err := approval(ch, &w)(t.Context(), "label\r", "echo \x1b[2J\nsecond")
	if err == nil || bytes.ContainsAny(w.Bytes(), "\r\x1b") || !strings.Contains(w.String(), `\nsecond`) {
		t.Fatal(w.String(), err)
	}
}

func TestRefuseConcurrentExecution(t *testing.T) {
	b := newBridge("")
	b.nativeShell = "/bin/sh"
	b.busy <- struct{}{}
	if _, err := b.execute(t.Context(), "android_shell", commandInput{Command: "echo hi"}); err == nil {
		t.Fatal("executed concurrently")
	}
}

func TestPinnedTransport(t *testing.T) {
	dir := t.TempDir()
	b := newBridge("this-phone")
	b.adb = filepath.Join(dir, "adb")
	setID := func(id string) {
		script := "#!/bin/sh\n[ \"$1\" = devices ] || exit 55\necho 'List of devices attached'\necho 'other device transport_id:1'\necho 'this-phone device transport_id:" + id + "'\n"
		if err := os.WriteFile(b.adb, []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	setID("2")
	b.approve = func(ctx context.Context, kind, cmd string) error { setID("3"); return nil }
	if _, err := b.execute(t.Context(), "adb_shell", commandInput{Command: "id"}); err == nil || !strings.Contains(err.Error(), "changed") {
		t.Fatal(err)
	}
}

func TestTimeoutKillsProcessGroup(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 150*time.Millisecond)
	defer cancel()
	start := time.Now()
	r, err := run(ctx, false, "/bin/sh", "-c", "sleep 10 & wait")
	if err != nil || !r.TimedOut || !errors.Is(ctx.Err(), context.DeadlineExceeded) || time.Since(start) > time.Second {
		t.Fatal(r, err)
	}
}
