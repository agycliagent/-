package main

import (
	"io"
	"os"
	"os/exec"
	"path/filepath"
)

const (
	termuxExecutable = "TERMUX_EXEC__PROC_SELF_EXE"
	androidLinker    = "/system/bin/linker64"
)

// Termux can preserve argv[0] while inserting the binary's absolute path
// at argv[1]. Unlike a libc main(), a pure Go entry point sees both.
// Only consume a verified self argument, never an arbitrary subcommand.
func androidArguments(argv []string, self string) []string {
	if len(argv) < 2 {
		return nil
	}
	arg := argv[1]
	if filepath.IsAbs(arg) && (arg == self || arg == argv[0] || filepath.Base(arg) == argv[0] ||
		(argv[0] == androidLinker && filepath.Base(arg) == "android-shell-mcp")) {
		return argv[2:]
	}
	return argv[1:]
}

func prepareTermuxADB(cmd *exec.Cmd, prefix, self string) {
	prepareTermuxPackage(cmd, "adb", prefix, self)
}

// Apply Termux's Go launch convention only to the two packaged ELF64
// utilities we use. Native Android sh and su never use this path.
func prepareTermuxPackage(cmd *exec.Cmd, tool, prefix, self string) {
	if tool != "adb" && tool != "cloudflared" {
		return
	}
	if !filepath.IsAbs(self) || !filepath.IsAbs(cmd.Path) {
		return
	}
	// Termux adb uses this marker to locate its daemon executable.
	// exec.Cmd resolves duplicate env keys in favor of the last entry.
	cmd.Env = append(cmd.Environ(), termuxExecutable+"="+cmd.Path)
	if !filepath.IsAbs(prefix) || cmd.Path != filepath.Join(prefix, "bin", tool) {
		return
	}
	f, err := os.Open(cmd.Path)
	if err != nil {
		return
	}
	defer f.Close()
	var header [5]byte
	if _, err = io.ReadFull(f, header[:]); err != nil || string(header[:]) != "\x7fELF\x02" {
		return
	}
	cmd.Args = append([]string{cmd.Args[0], cmd.Path}, cmd.Args[1:]...)
	cmd.Path = androidLinker
}
