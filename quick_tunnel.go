package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"regexp"
	"runtime"
	"strings"
	"syscall"
	"time"
)

// Run only when the operator explicitly selected --quick-tunnel on assist.
// An isolated configuration keeps user ingress rules out of this connection.
func quickTunnel(ctx context.Context, address string, tty io.Writer) error {
	cfg, err := os.CreateTemp("", "phone-quick-*.yml")
	if err != nil {
		return err
	}
	defer os.Remove(cfg.Name())
	if _, err = cfg.WriteString("{}\n"); err != nil {
		cfg.Close()
		return err
	}
	if err = cfg.Close(); err != nil {
		return err
	}
	cmd := exec.CommandContext(ctx, "cloudflared", "tunnel", "--config", cfg.Name(),
		"--no-autoupdate", "--metrics", "127.0.0.1:0", "--grace-period", "3s",
		"--url", "http://"+address, "--http-host-header", address)
	if cmd.Err != nil {
		return errors.New("未找到 cloudflared，请在 Termux 安装 cloudflared")
	}
	// Keep the Termux loader environment. Do not pass cloudflared account
	// settings, user tokens, debug logging or any preconfigured routes.
	for _, k := range []string{"HOME", "TMPDIR", "PATH", "PREFIX", "TERMUX__PREFIX", "TERMUX_APP__DATA_DIR",
		"ANDROID_ROOT", "ANDROID_DATA", "LD_PRELOAD", "LD_LIBRARY_PATH", "SSL_CERT_FILE", "SSL_CERT_DIR", "LANG"} {
		if v, ok := os.LookupEnv(k); ok {
			cmd.Env = append(cmd.Env, k+"="+v)
		}
	}
	if runtime.GOOS == "android" {
		prepareTermuxPackage(cmd, "cloudflared", os.Getenv("PREFIX"), os.Getenv(termuxExecutable))
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	cmd.WaitDelay = 2 * time.Second
	stream, err := cmd.StderrPipe()
	if err != nil {
		return err
	}
	cmd.Stdout = cmd.Stderr
	if err = cmd.Start(); err != nil {
		return err
	}
	fmt.Fprintln(tty, "正在请求 Cloudflare 临时 HTTPS 地址。请保持 Termux 在前台。")
	scanner := bufio.NewScanner(stream)
	visible := false
	ready := false
	expire := time.AfterFunc(90*time.Second, func() { _ = cmd.Process.Kill() })
	defer expire.Stop()
	var lastErr string
	for scanner.Scan() {
		line := scanner.Text()
		if !visible {
			if url := tunnelURL.FindString(line); url != "" {
				fmt.Fprintf(tty, "协助地址 %s/mcp\n请只把此地址发给已配对的控制端。\n", url)
				visible = true
			}
		}
		if visible && !ready && strings.Contains(line, "Registered tunnel connection") {
			ready = true
			expire.Stop()
			fmt.Fprintln(tty, "临时隧道已连通，等待控制端请求。Ctrl+C 可断开。")
		}
		if strings.Contains(line, " ERR ") || strings.Contains(line, "error=") {
			lastErr = line
		}
	}
	if scanner.Err() != nil {
		_ = cmd.Process.Kill()
	}
	err = cmd.Wait()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if lastErr != "" {
		fmt.Fprintf(tty, "cloudflared 错误 %q\n", lastErr[:min(280, len(lastErr))])
	}
	if err != nil {
		return fmt.Errorf("临时隧道已停止（请检查网络和 cloudflared 版本）: %w", err)
	}
	return errors.New("临时隧道已停止")
}

var tunnelURL = regexp.MustCompile(`https://[a-z0-9-]+\.trycloudflare\.com\b`)
