package main

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func assistClient(t *testing.T, mode string, b *bridge) *mcp.ClientSession {
	t.Helper()
	serverSide, clientSide := mcp.NewInMemoryTransports()
	s := newAssistServer(options{mode: mode, su: true}, b)
	session, err := s.Connect(t.Context(), serverSide, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { session.Close() })
	client := mcp.NewClient(&mcp.Implementation{Name: "assist-test", Version: "1"}, nil)
	cs, err := client.Connect(t.Context(), clientSide, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { cs.Close() })
	return cs
}

func assistInvoke(t *testing.T, cs *mcp.ClientSession, name string, args any, wantError bool) string {
	t.Helper()
	r, err := cs.CallTool(t.Context(), &mcp.CallToolParams{Name: name, Arguments: args})
	if err != nil {
		t.Fatal(name, err)
	}
	if r.IsError != wantError || len(r.Content) == 0 {
		t.Fatalf("%s(%v) returned %+v", name, args, r)
	}
	return r.Content[0].(*mcp.TextContent).Text
}

// Record the exact argument sent to the fake shell without evaluating it.
func assistBridge(t *testing.T) *bridge {
	t.Helper()
	b := newBridge("")
	dir := t.TempDir()
	b.adb = filepath.Join(dir, "adb")
	b.nativeShell = filepath.Join(dir, "native")
	b.su = filepath.Join(dir, "forbidden")
	const fakeADB = `#!/bin/sh
if [ "$1" = devices ]; then
    printf 'List of devices attached\nphone device transport_id:4\n'
    exit 0
fi
[ "$#" = 6 ] && [ "$1 $2 $3 $4 $5" = "-s phone shell -n -T" ] || exit 88
printf 'adb:%s\n' "$6"
case "$ASSIST_FAKE_ERROR" in
    exit) echo "command failed" >&2; exit 7 ;;
    am) echo "Error: Activity not started" >&2 ;;
esac
`
	const fakeLocal = `#!/bin/sh
[ "$#" = 2 ] && [ "$1" = -c ] || exit 89
printf 'native:%s\n' "$2"
`
	for path, code := range map[string]string{b.adb: fakeADB, b.nativeShell: fakeLocal} {
		if err := os.WriteFile(path, []byte(code), 0700); err != nil {
			t.Fatal(err)
		}
	}
	return b
}

func TestAssistExposureAndIdentity(t *testing.T) {
	const all = "phone_display phone_identity phone_key phone_settings phone_swipe phone_tap"
	for _, tc := range []struct{ mode, tools, identity string }{
		{"local", "phone_identity", "native:id"},
		{"both", all, "native:id"},
		{"adb", all, "adb:id"},
	} {
		t.Run(tc.mode, func(t *testing.T) {
			b := assistBridge(t)
			var approvals atomic.Int32
			b.approve = func(_ context.Context, _, _ string) error { approvals.Add(1); return nil }
			cs := assistClient(t, tc.mode, b)
			list, err := cs.ListTools(t.Context(), nil)
			if err != nil {
				t.Fatal(err)
			}
			var names []string
			for _, tool := range list.Tools {
				names = append(names, tool.Name)
			}
			if got := strings.Join(names, " "); got != tc.tools {
				t.Fatalf("unexpected tools %q", got)
			}
			out := assistInvoke(t, cs, "phone_identity", nil, false)
			if !strings.Contains(out, tc.identity) || approvals.Load() != 1 {
				t.Fatal(out, approvals.Load())
			}
		})
	}
}

func TestAssistApprovedCommands(t *testing.T) {
	b := assistBridge(t)
	approved := make(chan string, 16)
	b.approve = func(_ context.Context, label, cmd string) error {
		approved <- label + "/" + cmd
		return nil
	}
	cs := assistClient(t, "both", b)
	for _, tc := range []struct {
		name string
		args any
		want string
	}{
		{"phone_display", nil, "wm size"},
		{"phone_settings", nil, "am start -a android.settings.SETTINGS -p com.android.settings"},
		{"phone_key", assistKeyInput{"home"}, "input keyevent KEYCODE_HOME"},
		{"phone_key", assistKeyInput{"back"}, "input keyevent KEYCODE_BACK"},
		{"phone_key", assistKeyInput{"recents"}, "input keyevent KEYCODE_APP_SWITCH"},
		{"phone_tap", assistTapInput{0, 16383}, "input tap 0 16383"},
		{"phone_swipe", assistSwipeInput{1, 2, 3, 4, 50}, "input swipe 1 2 3 4 50"},
		{"phone_swipe", assistSwipeInput{0, 11, 16383, 42, 3000}, "input swipe 0 11 16383 42 3000"},
	} {
		out := assistInvoke(t, cs, tc.name, tc.args, false)
		if !strings.Contains(out, "adb:"+tc.want) || len(approved) != 1 || <-approved != "adb_shell phone/"+tc.want {
			t.Fatalf("unexpected approval or execution for %s: %s", tc.name, out)
		}
	}
}

func TestAssistRejectsInvalidArgumentsBeforeApproval(t *testing.T) {
	b := assistBridge(t)
	var approvals atomic.Int32
	b.approve = func(_ context.Context, _, _ string) error {
		approvals.Add(1)
		return errors.New("unexpected approval")
	}
	cs := assistClient(t, "both", b)
	for _, tc := range []struct {
		name string
		args any
	}{
		{"phone_identity", map[string]any{"command": "id"}},
		{"phone_settings", map[string]any{"package": "other"}},
		{"phone_key", assistKeyInput{"home; id"}},
		{"phone_key", assistKeyInput{"power"}},
		{"phone_tap", assistTapInput{-1, 0}},
		{"phone_tap", assistTapInput{0, 16384}},
		{"phone_tap", map[string]any{"x": 10}},
		{"phone_tap", map[string]any{"x": nil, "y": 0}},
		{"phone_tap", map[string]any{"x": "5; id", "y": 0}},
		{"phone_tap", map[string]any{"x": 1.25, "y": 2}},
		{"phone_swipe", assistSwipeInput{0, 1, 2, -1, 300}},
		{"phone_swipe", assistSwipeInput{0, 1, 16384, 2, 300}},
		{"phone_swipe", assistSwipeInput{1, 2, 3, 4, 49}},
		{"phone_swipe", assistSwipeInput{1, 2, 3, 4, 3001}},
	} {
		assistInvoke(t, cs, tc.name, tc.args, true)
		if approvals.Load() != 0 {
			t.Fatalf("invalid arguments reached approval: %+v", tc)
		}
	}
}

func TestAssistRequiresApproval(t *testing.T) {
	for _, deny := range []bool{false, true} {
		b := assistBridge(t)
		want := "approval is unavailable"
		if deny {
			want = "refused locally"
			b.approve = func(context.Context, string, string) error { return errors.New("refused locally") }
		}
		cs := assistClient(t, "both", b)
		for _, name := range []string{"phone_identity", "phone_display"} {
			if out := assistInvoke(t, cs, name, nil, true); !strings.Contains(out, want) {
				t.Fatal(name, out)
			}
		}
	}
}

func TestAssistCommandFailures(t *testing.T) {
	b := assistBridge(t)
	b.approve = func(context.Context, string, string) error { return nil }
	cs := assistClient(t, "adb", b)
	t.Setenv("ASSIST_FAKE_ERROR", "exit")
	if out := assistInvoke(t, cs, "phone_display", nil, true); !strings.Contains(out, "command failed") {
		t.Fatal(out)
	}
	t.Setenv("ASSIST_FAKE_ERROR", "am")
	if out := assistInvoke(t, cs, "phone_settings", nil, true); !strings.Contains(out, "Activity not started") {
		t.Fatal(out)
	}
}
