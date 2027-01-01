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

const appVersion = "1.4.0"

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
	link   *connection
}

// A reconnect keeps the public URL and signing challenge, but a successful
// handshake and an outstanding approval belong to just one connection.
type connection struct {
	ctx              context.Context
	cancel           context.CancelFunc
	online, verified bool
}

func (p *phone) resetLink(ctx context.Context) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	wasOnline := p.link != nil && p.link.online
	if p.link != nil {
		p.link.cancel()
	}
	lifetime, cancel := context.WithCancel(ctx)
	p.link = &connection{ctx: lifetime, cancel: cancel}
	if wasOnline && ctx.Err() == nil {
		return p.out.Encode(map[string]string{"event": "offline"})
	}
	return nil
}

func (p *phone) online(url, session string) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if err := p.link.ctx.Err(); err != nil {
		return err
	}
	if p.link.online {
		return nil
	}
	if err := p.out.Encode(map[string]string{"event": "online", "url": url + "/mcp", "session": session}); err != nil {
		return err
	}
	p.link.online = true
	if p.link.verified {
		return p.out.Encode(map[string]string{"event": "verified"})
	}
	return nil
}

// This middleware is inside auth.protect. Wait for the SDK to accept a
// JSON-RPC call, rather than trusting a method name in the HTTP request.
func (p *phone) watchController(next mcp.MethodHandler) mcp.MethodHandler {
	return func(ctx context.Context, method string, req mcp.Request) (mcp.Result, error) {
		result, err := next(ctx, method, req)
		if err != nil || result == nil || !req.GetID().IsValid() || ctx.Err() != nil {
			return result, err
		}
		switch method {
		case "initialize":
			params, ok := req.GetParams().(*mcp.InitializeParams)
			if !ok || params == nil || params.ProtocolVersion == "" || params.ClientInfo == nil || params.ClientInfo.Name == "" || params.ClientInfo.Version == "" || params.Capabilities == nil {
				return result, nil
			}
		case "tools/list":
		default:
			return result, nil
		}
		life, ok := ctx.Value(lifetimeKey{}).(requestLifetime)
		if !ok {
			return result, nil
		}
		p.mu.Lock()
		defer p.mu.Unlock()
		if life.link == p.link && life.link.ctx.Err() == nil && life.request.Err() == nil && !p.link.verified {
			p.link.verified = true
			// If registration logs arrive later, online() flushes this event.
			if p.link.online {
				err = p.out.Encode(map[string]string{"event": "verified"})
			}
		}
		return result, err
	}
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

func (p *phone) review(ctx context.Context, life requestLifetime, tool string, args any) (string, error) {
	id := randomHex(16)
	p.mu.Lock()
	if p.link != life.link || !p.link.online || p.link.ctx.Err() != nil || life.request.Err() != nil || ctx.Err() != nil {
		p.mu.Unlock()
		return "", errors.New("phone connection is unavailable")
	}
	if p.active != "" {
		p.mu.Unlock()
		return "", errors.New("a request is awaiting local approval")
	}
	p.active = id
	ch := make(chan ack, 1)
	p.answer = ch
	err := p.out.Encode(map[string]any{"event": "request", "id": id, "tool": tool, "args": args})
	p.mu.Unlock()
	defer func() {
		p.mu.Lock()
		_ = p.out.Encode(map[string]any{"event": "clear", "id": id})
		p.active = ""
		p.answer = nil
		p.mu.Unlock()
	}()
	if err != nil {
		return "", err
	}
	select {
	case <-ctx.Done():
		return "", ctx.Err()
	case <-life.link.ctx.Done():
		return "", errors.New("phone connection interrupted")
	case <-life.request.Done():
		return "", life.request.Err()
	case <-time.After(55 * time.Second):
		return "", errors.New("phone confirmation timed out")
	case a := <-ch:
		if ctx.Err() != nil || life.link.ctx.Err() != nil || life.request.Err() != nil {
			return "", errors.New("phone connection interrupted")
		}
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
		life, ok := ctx.Value(lifetimeKey{}).(requestLifetime)
		if !ok {
			return nil, output{}, errors.New("missing request lifetime")
		}
		v, err := p.review(ctx, life, name, args)
		return nil, output{v, 0}, err
	})
}

type lifetimeKey struct{}
type requestLifetime struct {
	request context.Context
	link    *connection
}

func (p *phone) handler(auth *controllerAuth, gestures bool) http.Handler {
	s := mcp.NewServer(&mcp.Implementation{Name: "android-phone-assist", Version: appVersion}, &mcp.ServerOptions{
		Instructions: "The phone owner selects session consent or per-call approval. Settings and optional input require the unlocked, focused assistance app. Input is supervised, with taps and swipes only in split screen. Never interact with security prompts, passwords or payments. Never retry uncertain operations."})
	s.AddReceivingMiddleware(p.watchController)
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
		p.mu.Lock()
		life := requestLifetime{request: r.Context(), link: p.link}
		p.mu.Unlock()
		if life.link == nil || life.link.ctx.Err() != nil {
			http.Error(w, "connection unavailable", http.StatusServiceUnavailable)
			return
		}
		h.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), lifetimeKey{}, life)))
	}))
}

var publicURL = regexp.MustCompile(`(https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.trycloudflare\.com)(?:[[:space:]|"/]|$)`)
var retryableStatus = regexp.MustCompile(`(?i)(?:HTTP(?:/[0-9.]+)? |status(?: code)?[ :=]+)5[0-9]{2}\b`)
var rateLimited = regexp.MustCompile(`(?i)(?:HTTP(?:/[0-9.]+)? |status(?: code)?[ :=]+)429\b|too many requests`)

const startupLimit = 90 * time.Second

func (p *phone) tunnel(ctx context.Context, addr, helper, session string) error {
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
	// Only startup can create another Quick Tunnel. Both the startup budget
	// and the session lifetime are shared across attempts.
	deadline := time.Now().Add(startupLimit)
	for attempt := 1; ; attempt++ {
		if ctx.Err() != nil {
			return nil
		}
		retry, err := p.tunnelAttempt(ctx, deadline, addr, helper, cfg.Name(), session)
		if ctx.Err() != nil {
			return nil
		}
		delay := time.Duration(attempt) * time.Second
		if !retry || attempt >= 3 || time.Until(deadline) <= delay {
			return err
		}
		if err := p.resetLink(ctx); err != nil {
			return err
		}
		if err := p.emit(map[string]any{"event": "retry", "attempt": attempt + 1}); err != nil {
			return err
		}
		select {
		case <-ctx.Done():
			return nil
		case <-time.After(delay):
		}
	}
}

func (p *phone) tunnelAttempt(ctx context.Context, deadline time.Time, addr, helper, config, session string) (bool, error) {
	if time.Until(deadline) <= 0 {
		return false, errors.New("建立连接超时，请检查网络后重试")
	}
	attempt, cancel := context.WithCancel(ctx)
	defer cancel()
	cmd := exec.CommandContext(attempt, helper, "tunnel", "--config", config, "--no-autoupdate", "--metrics", "127.0.0.1:0", "--grace-period", "2s", "--url", "http://"+addr, "--http-host-header", addr)
	cmd.SysProcAttr = &syscall.SysProcAttr{Pdeathsig: syscall.SIGKILL, Setpgid: true}
	cmd.Cancel = func() error {
		err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL)
		if errors.Is(err, syscall.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
	// Bound log draining if a descendant inherits cloudflared's descriptors.
	// The helper's raw logs never reach Android's IPC or the terminal.
	cmd.WaitDelay = 500 * time.Millisecond
	stream, logs := io.Pipe()
	cmd.Stdout, cmd.Stderr = logs, logs
	if err := cmd.Start(); err != nil {
		_ = logs.Close()
		_ = stream.Close()
		return false, errors.New("无法启动内置的隧道组件")
	}
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		_ = cmd.Wait()
		_ = logs.Close()
	}()
	timer := time.AfterFunc(time.Until(deadline), cancel)
	defer func() {
		timer.Stop()
		cancel()
		_ = stream.Close()
		<-finished
	}()
	scan := bufio.NewScanner(stream)
	var url string
	var registered, ready, everOnline, transient, permanent bool
	cause := "请检查网络后重试"
	for scan.Scan() {
		if attempt.Err() != nil {
			break
		}
		line := scan.Text()
		if url == "" {
			if m := publicURL.FindStringSubmatch(line); m != nil {
				url = m[1]
			}
		}
		if (registered || ready) && (strings.Contains(line, "Unregistered tunnel connection") ||
			strings.Contains(line, "Retrying connection in up to") ||
			strings.Contains(line, "Connection terminated")) {
			registered, ready = false, false
			if err := p.resetLink(ctx); err != nil {
				return false, err
			}
		}
		if strings.Contains(line, "Registered tunnel connection") {
			registered = true
		}
		if registered && url != "" && !ready {
			if !everOnline && (!timer.Stop() || !time.Now().Before(deadline)) {
				return false, errors.New("建立连接超时，请检查网络后重试")
			}
			ready, everOnline = true, true
			if err := p.online(url, session); err != nil {
				return false, err
			}
		}
		if permanent {
			continue
		}
		lower := strings.ToLower(line)
		switch {
		case strings.Contains(lower, "x509:"):
			permanent = true
			cause = "无法验证证书，请检查设备时间或网络"
		case rateLimited.MatchString(line):
			permanent = true
			cause = "临时通道服务繁忙，请稍后再试"
		case strings.Contains(lower, "no such host"), strings.Contains(lower, "lookup "), strings.Contains(lower, "dns query failed"):
			transient = true
			cause = "域名解析失败，请检查 DNS 或更换网络"
		case strings.Contains(lower, "timeout"), strings.Contains(lower, "deadline exceeded"):
			transient = true
			cause = "网络超时，请检查连接或更换网络"
		case retryableStatus.MatchString(line), strings.Contains(lower, "connection reset"),
			strings.Contains(lower, "connection refused"), strings.Contains(lower, "network is unreachable"),
			strings.Contains(lower, "no route to host"), strings.Contains(lower, "unexpected eof"),
			strings.Contains(lower, "network is down"), strings.HasSuffix(strings.TrimSpace(lower), ": eof"),
			strings.Contains(lower, "temporary failure"), strings.Contains(lower, "temporary network"):
			transient = true
		}
	}
	if attempt.Err() != nil {
		return false, errors.New("建立连接超时，请检查网络后重试")
	}
	if scan.Err() != nil {
		return false, errors.New("无法读取隧道状态")
	}
	return !everOnline && transient && !permanent, errors.New("隧道已结束，" + cause)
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
	if err := p.resetLink(ctx); err != nil {
		return err
	}
	srv := &http.Server{Handler: p.handler(auth, profile == "gestures"), BaseContext: func(net.Listener) context.Context { return ctx },
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 75 * time.Second, IdleTimeout: 35 * time.Second, MaxHeaderBytes: 16384}
	go p.read(os.Stdin, cancel)
	if err := p.emit(map[string]string{"event": "listening", "address": listener.Addr().String()}); err != nil {
		return err
	}
	go func() { _ = srv.Serve(listener); cancel() }()
	finished := make(chan error, 1)
	go func() { finished <- p.tunnel(ctx, listener.Addr().String(), helper, auth.session); cancel() }()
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
