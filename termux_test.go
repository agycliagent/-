package main

import (
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestAndroidArguments(t *testing.T) {
	const stage = "/data/data/com.termux/files/usr/bin/.android-shell-mcp.123456/new"
	const name = "android-shell-mcp"
	const installed = "/data/data/com.termux/files/usr/bin/" + name
	for _, tc := range []struct {
		label, self string
		argv, want  []string
	}{
		{"staged", stage, []string{stage, stage, "doctor", "--mode", "local"}, []string{"doctor", "--mode", "local"}},
		{"no-marker", "", []string{stage, stage, "doctor"}, []string{"doctor"}},
		{"installed", installed, []string{name, installed, "http", "--mode", "both"}, []string{"http", "--mode", "both"}},
		{"via-path", "", []string{name, installed, "http"}, []string{"http"}},
		{"custom-argv0", installed, []string{"alias", installed, "version"}, []string{"version"}},
		{"linker", stage, []string{androidLinker, stage, "doctor"}, []string{"doctor"}},
		{"direct", "", []string{stage, "doctor", "--mode", "local"}, []string{"doctor", "--mode", "local"}},
		{"normal-stdio", installed, []string{name, "stdio", "--mode", "adb"}, []string{"stdio", "--mode", "adb"}},
		{"implicit-stdio", installed, []string{name, installed}, nil},
		{"no-args", "", []string{name}, nil},
		{"unrelated", installed, []string{name, "/other/file", "http"}, []string{"/other/file", "http"}},
		{"typo", stage, []string{stage, stage, "doctro"}, []string{"doctro"}},
	} {
		t.Run(tc.label, func(t *testing.T) {
			got := androidArguments(tc.argv, tc.self)
			if !slices.Equal(got, tc.want) {
				t.Fatalf("got %q want %q", got, tc.want)
			}
		})
	}
}

func TestTermuxADB(t *testing.T) {
	prefix := t.TempDir()
	if err := os.Mkdir(filepath.Join(prefix, "bin"), 0700); err != nil {
		t.Fatal(err)
	}
	adb := filepath.Join(prefix, "bin", "adb")
	probe := "printf '%s' 'a b' && id"
	parent := filepath.Join(prefix, "bin", "android-shell-mcp")
	t.Setenv(termuxExecutable, parent)
	for _, tc := range []struct {
		label, header, self, base string
		linked                    bool
	}{
		{"package", "\x7fELF\x02", parent, prefix, true},
		{"direct", "\x7fELF\x02", "", prefix, false},
		{"other-package", "\x7fELF\x02", parent, "/other", false},
		{"script", "#!/bin/sh", parent, prefix, false},
		{"short", "ELF", parent, prefix, false},
	} {
		t.Run(tc.label, func(t *testing.T) {
			if err := os.WriteFile(adb, []byte(tc.header), 0700); err != nil {
				t.Fatal(err)
			}
			cmd := exec.CommandContext(context.Background(), adb, "shell", "-n", "-T", probe)
			before := slices.Clone(cmd.Args)
			prepareTermuxADB(cmd, tc.base, tc.self)
			if tc.linked {
				if cmd.Path != androidLinker || cmd.Args[0] != adb || !slices.Equal(cmd.Args[1:], before) {
					t.Fatalf("unexpected invocation: %q %q", cmd.Path, cmd.Args)
				}
				if !slices.Contains(cmd.Environ(), termuxExecutable+"="+adb) || slices.Contains(cmd.Environ(), termuxExecutable+"="+parent) {
					t.Fatal("wrong adb marker")
				}
			} else if cmd.Path != adb || !slices.Equal(cmd.Args, before) {
				t.Fatalf("changed direct invocation: %q %q", cmd.Path, cmd.Args)
			}
		})
	}
}

func TestTermuxDoctor(t *testing.T) {
	b := newBridge("")
	b.nativeShell = filepath.Join(t.TempDir(), "mock-sh")
	if err := os.WriteFile(b.nativeShell, []byte("#!/bin/sh\n[ \"$1\" = -c ] && [ \"$2\" = 'id && getprop ro.build.version.release' ] || exit 2\nprintf 'uid=10001(mock)\\n13\\n'\n"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := doctor(t.Context(), options{mode: "local"}, b); err != nil {
		t.Fatal(err)
	}
	if err := start(t.Context(), androidArguments([]string{"/bin/new", "/bin/new", "doctro"}, "")); err == nil || !strings.Contains(err.Error(), "doctro") {
		t.Fatalf("bad subcommand: %v", err)
	}
}
