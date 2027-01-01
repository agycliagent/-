//go:build phoneapk

// The APK has its own executable. It links the existing controller authentication
// and the official MCP SDK, but never links the Termux shell or ADB backends.
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

const appVersion = "1.2.0"

func randomHex(n int) string { b := make([]byte, n); rand.Read(b); return hex.EncodeToString(b) }

type ack struct {
	ID    string `json:"id"`
	OK    bool   `json:"ok"`
	Value string `json:"value"`
}
type phone struct {
	mu     sync.Mutex
	out    *json.Encoder
	active string
	answer chan ack
}

func (p *phone) emit(v any) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.out.Encode(v)
}
func (p *phone) read(r io.Reader, cancel context.CancelFunc) {
	defer cancel() // A broken parent pipe always shuts down the listener and tunnel.
	scan := bufio.NewScanner(r)
	for scan.Scan() {
		var a ack
		if json.Unmarshal(scan.Bytes(), &a) != nil || a.ID == "" || len(a.Value) > 4096 {
			return
		}
		p.mu.Lock()
		if a.ID == p.active {
			select {
			case p.answer <- a:
			default:
			}
		}
		p.mu.Unlock()
	}
}

func (p *phone) review(ctx context.Context, tool string, args any) (string, error) {
	id := randomHex(16)
	p.mu.Lock()
	if p.active != "" {
		p.mu.Unlock()
		return "", errors.New("a request is awaiting local approval")
	}
	p.active = id
	ch := make(chan ack, 1)
	p.answer = ch
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		_ = p.out.Encode(map[string]any{"event": "clear", "id": id})
		p.active = ""
		p.answer = nil
		p.mu.Unlock()
	}()
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if err := p.emit(map[string]any{"event": "request", "id": id, "tool": tool, "args": args}); err != nil {
		return "", err
	}
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case <-time.After(55 * time.Second):
		return "", errors.New("phone confirmation timed out")
	case a := <-ch:
		if !a.OK {
			return "", fmt.Errorf("not completed on phone: %s", a.Value)
		}
		return a.Value, nil
	}
}

type none struct{}
type keyArg struct {
	Key string `json:"key"`
}
type tapArg struct {
	X int `json:"x"`
	Y int `json:"y"`
}
type swipeArg struct {
	X1       int `json:"x1"`
	Y1       int `json:"y1"`
	X2       int `json:"x2"`
	Y2       int `json:"y2"`
	Duration int `json:"duration_ms"`
}
type output struct {
	Stdout string `json:"stdout"`
	Exit   int    `json:"exit_code"`
}

func coords(a ...int) bool {
	for _, v := range a {
		if v < 0 || v > 16383 {
			return false
		}
	}
	return true
}
func valid(a any) bool {
	switch v := a.(type) {
	case none:
		return true
	case keyArg:
		return v.Key == "home" || v.Key == "back" || v.Key == "recents"
	case tapArg:
		return coords(v.X, v.Y)
	case swipeArg:
		return coords(v.X1, v.Y1, v.X2, v.Y2) && v.Duration >= 50 && v.Duration <= 3000
	}
	return false
}
func register[T any](p *phone, s *mcp.Server, name, description string) {
	t := &mcp.Tool{Name: name, Description: description}
	if name == "phone_identity" || name == "phone_display" {
		t.Annotations = &mcp.ToolAnnotations{ReadOnlyHint: true}
	}
	mcp.AddTool(s, t, func(ctx context.Context, _ *mcp.CallToolRequest, args T) (*mcp.CallToolResult, output, error) {
		if !valid(args) {
			return nil, output{}, errors.New("invalid arguments")
		}
		lifetime, done := context.WithCancel(ctx)
		defer done()
		if transport, ok := ctx.Value(lifetimeKey{}).(context.Context); ok {
			stop := context.AfterFunc(transport, done)
			defer stop()
			if transport.Err() != nil {
				return nil, output{}, transport.Err()
			}
		}
		v, err := p.review(lifetime, name, args)
		return nil, output{v, 0}, err
	})
}

type lifetimeKey struct{}

func (p *phone) handler(auth *controllerAuth, gestures bool) http.Handler {
	s := mcp.NewServer(&mcp.Implementation{Name: "android-phone-assist", Version: appVersion}, &mcp.ServerOptions{
		Instructions: "Each call needs fresh, visible user approval. Never approve security prompts, handle passwords or payments, or retry an uncertain operation. Taps and swipes require split screen and owner verification."})
	register[none](p, s, "phone_identity", "Read the app identity with id, as the normal Android app user.")
	register[none](p, s, "phone_display", "Read display bounds in physical pixels for the current rotation.")
	register[none](p, s, "phone_settings", "Open Android Settings without changing any settings.")
	if gestures {
		register[keyArg](p, s, "phone_key", "Request one system key: home, back, or recents. Back affects the focused window.")
		register[tapArg](p, s, "phone_tap", "Request one tap in the other split-screen pane, x,y in display pixels.")
		register[swipeArg](p, s, "phone_swipe", "Request one swipe in the other split-screen pane. Display pixels and duration_ms from 50 to 3000.")
	}
	h := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return s },
		&mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true, MaxRequestBodyBytes: 32768, PropagateRequestCancellation: true})
	return auth.protect(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), lifetimeKey{}, r.Context())))
	}))
}

var publicURL = regexp.MustCompile(`https://[a-z0-9-]+\.trycloudflare\.com\b`)

func (p *phone) tunnel(ctx context.Context, addr, helper string) error {
	cfg, err := os.CreateTemp("", "assist-*.yml")
	if err != nil {
		return err
	}
	defer os.Remove(cfg.Name())
	_, err = cfg.WriteString("{}\n")
	ce := cfg.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	cmd := exec.CommandContext(ctx, helper, "tunnel", "--config", cfg.Name(), "--no-autoupdate", "--metrics", "127.0.0.1:0", "--grace-period", "2s", "--url", "http://"+addr, "--http-host-header", addr)
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL}
	stream, err := cmd.StderrPipe()
	if err != nil {
		return err
	}
	cmd.Stdout = cmd.Stderr
	if err = cmd.Start(); err != nil {
		return errors.New("无法启动内置的隧道组件")
	}
	timeout := time.AfterFunc(90*time.Second, func() { _ = cmd.Process.Kill() })
	defer timeout.Stop()
	scan := bufio.NewScanner(stream)
	var url string
	registered, ready := false, false
	cause := "请检查网络后重试"
	for scan.Scan() {
		line := scan.Text()
		if url == "" {
			url = publicURL.FindString(line)
		}
		if ready && (strings.Contains(line, "Unregistered tunnel connection") ||
			strings.Contains(line, "Retrying connection in up to") ||
			strings.Contains(line, "Connection terminated")) {
			registered, ready = false, false
			_ = p.emit(map[string]string{"event": "offline"})
		}
		if strings.Contains(line, "Registered tunnel connection") {
			registered = true
		}
		if registered && url != "" && !ready {
			timeout.Stop()
			ready = true
			_ = p.emit(map[string]string{"event": "online", "url": url + "/mcp"})
		}
		switch {
		case strings.Contains(line, "x509:"):
			cause = "无法验证证书，请检查设备时间或网络"
		case strings.Contains(line, "no such host"), strings.Contains(line, "dial udp [::1]:53"):
			cause = "域名解析失败，请检查 DNS 或更换网络"
		case strings.Contains(line, "429"):
			cause = "临时通道服务繁忙，请稍后再试"
		case strings.Contains(line, "timeout"):
			cause = "网络超时，请检查连接或更换网络"
		}
	}
	if scan.Err() != nil {
		_ = cmd.Process.Kill()
	}
	_ = cmd.Wait()
	if ctx.Err() != nil {
		return nil
	}
	return errors.New("隧道已结束，" + cause)
}

func (p *phone) run(key, profile, helper string) error {
	if os.Getuid() == 0 {
		return errors.New("协助服务仅以普通应用身份运行")
	}
	if profile != "basic" && profile != "gestures" {
		return errors.New("不支持的协助模式")
	}
	auth, err := newControllerAuth(key)
	if err != nil {
		return err
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return errors.New("无法创建本机连接")
	}
	defer listener.Close()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	ctx, cancel := context.WithTimeout(ctx, time.Hour)
	defer cancel()
	srv := &http.Server{Handler: p.handler(auth, profile == "gestures"), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 75 * time.Second, IdleTimeout: 35 * time.Second, MaxHeaderBytes: 16384, ErrorLog: nil}
	go p.read(os.Stdin, cancel)
	_ = p.emit(map[string]string{"event": "listening", "address": listener.Addr().String()})
	go func() { _ = srv.Serve(listener); cancel() }()
	finished := make(chan error, 1)
	go func() { finished <- p.tunnel(ctx, listener.Addr().String(), helper); cancel() }()
	<-ctx.Done()
	_ = srv.Close()
	return <-finished
}
func main() {
	if len(os.Args) != 3 {
		os.Exit(2)
	}
	p := &phone{out: json.NewEncoder(os.Stdout)}
	// Only the installed sibling executable is eligible as the tunnel helper.
	exe, err := os.Executable()
	if err == nil {
		err = p.run(os.Args[1], os.Args[2], filepath.Join(filepath.Dir(exe), "libtunnel.so"))
	}
	if err != nil {
		_ = p.emit(map[string]string{"event": "error", "message": err.Error()})
		os.Exit(1)
	}
}
