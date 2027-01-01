package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"
)

const (
	maxOutput  = 64 << 10
	maxCommand = 16 << 10
	systemPath = "/system/bin:/system/xbin:/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:/system_ext/bin:/odm/bin:/vendor/bin:/vendor/xbin"
)

type commandInput struct {
	Command string `json:"command" jsonschema:"One non-interactive Android shell command, up to 16384 bytes. No adb shell prefix."`
	Timeout *int   `json:"timeout_seconds,omitempty" jsonschema:"Time limit in seconds from 1 to 60. Defaults to 15."`
}

type result struct {
	Stdout    string `json:"stdout"`
	Stderr    string `json:"stderr"`
	ExitCode  int    `json:"exit_code"`
	Truncated bool   `json:"truncated"`
	TimedOut  bool   `json:"timed_out"`
}

func (r result) failed() bool { return r.ExitCode != 0 || r.TimedOut }

// Keep consuming after the limit to prevent a child blocked on a full pipe.
type limitedWriter struct {
	buf       bytes.Buffer
	truncated bool
}

func (w *limitedWriter) Write(p []byte) (int, error) {
	n := min(len(p), maxOutput-w.buf.Len())
	_, _ = w.buf.Write(p[:n])
	if n < len(p) {
		w.truncated = true
	}
	return len(p), nil
}

func (in commandInput) validate() (time.Duration, error) {
	if strings.TrimSpace(in.Command) == "" || strings.IndexByte(in.Command, 0) >= 0 || len(in.Command) > maxCommand || !utf8.ValidString(in.Command) {
		return 0, errors.New("command must be 1–16384 bytes of nonblank UTF-8 without NUL")
	}
	if in.Timeout == nil {
		return 15 * time.Second, nil
	}
	if *in.Timeout < 1 || *in.Timeout > 60 {
		return 0, errors.New("timeout_seconds must be 1–60")
	}
	return time.Duration(*in.Timeout) * time.Second, nil
}

// Native tools must not inherit Termux's LD_PRELOAD, PATH or client secrets.
// adb needs Termux's own environment and pairing keys. No command is
// interpolated by a shell on the adb host.
func run(ctx context.Context, native bool, file string, args ...string) (result, error) {
	var stdout, stderr limitedWriter
	cmd := exec.CommandContext(ctx, file, args...)
	if !native && runtime.GOOS == "android" && file == "adb" && cmd.Err == nil {
		prepareTermuxADB(cmd, os.Getenv("PREFIX"), os.Getenv(termuxExecutable))
	}
	if native {
		cmd.Dir = "/"
		cmd.Env = []string{"PATH=" + systemPath, "ANDROID_ROOT=/system", "ANDROID_DATA=/data", "LANG=C.UTF-8"}
		for _, key := range []string{"HOME", "TMPDIR", "ANDROID_RUNTIME_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT", "ANDROID_TZDATA_ROOT", "BOOTCLASSPATH", "SYSTEMSERVERCLASSPATH", "DEX2OATBOOTCLASSPATH", "EXTERNAL_STORAGE"} {
			if v, ok := os.LookupEnv(key); ok {
				cmd.Env = append(cmd.Env, key+"="+v)
			}
		}
	}
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	cmd.Cancel = func() error {
		err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
		if errors.Is(err, syscall.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
	cmd.WaitDelay = 500 * time.Millisecond
	err := cmd.Run()
	r := result{Stdout: stdout.buf.String(), Stderr: stderr.buf.String(), Truncated: stdout.truncated || stderr.truncated}
	if err == nil {
		return r, nil
	}
	r.ExitCode = -1
	var exit *exec.ExitError
	switch {
	case ctx.Err() != nil:
		r.TimedOut = errors.Is(ctx.Err(), context.DeadlineExceeded)
		r.Stderr += "\n" + ctx.Err().Error() + "; remote or elevated process state unknown. Check before retrying."
	case errors.As(err, &exit):
		r.ExitCode = exit.ExitCode()
	case errors.Is(err, exec.ErrWaitDelay):
		r.Stderr += "\nchild kept output open after command exit"
		r.Truncated = true
	default:
		return result{}, fmt.Errorf("start %s: %w", file, err)
	}
	return r, nil
}
