package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func randomHex(n int) string {
	b := make([]byte, n)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func approval(input <-chan string, terminal io.Writer) func(context.Context, string, string) error {
	return func(ctx context.Context, label, command string) error {
		code := randomHex(3)
		// Print quoted text so control bytes cannot rewrite the approval prompt.
		fmt.Fprintf(terminal, "\n请求 %q\n命令 %q\n确认执行请输入 %s 后回车。其他输入拒绝，40 秒超时。\n> ", label, command, code)
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(40 * time.Second):
			return errors.New("local approval timed out")
		case line, ok := <-input:
			if !ok || line != code {
				return errors.New("denied on the local terminal")
			}
			return nil
		}
	}
}

func protocolHandler(ctx context.Context, s *mcp.Server) http.Handler {
	h := mcp.NewStreamableHTTPHandler(func(*http.Request) *mcp.Server { return s },
		&mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true, MaxRequestBodyBytes: 128 << 10, PropagateRequestCancellation: true})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if r.URL.Path != "/mcp" || r.URL.RawQuery != "" {
			http.NotFound(w, r)
			return
		}
		if len(r.Header.Values("Origin")) != 0 {
			http.Error(w, "Browser access disabled", 403)
			return
		}
		// Cancel the tool on Ctrl+C without tearing down the SDK response
		// until the pending request has received a clean error.
		lifetime, cancel := context.WithCancel(r.Context())
		stop := context.AfterFunc(ctx, cancel)
		defer stop()
		defer cancel()
		if ctx.Err() != nil {
			http.Error(w, "Stopping", 503)
			return
		}
		h.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), transportKey{}, lifetime)))
	})
}

func protectedHandler(ctx context.Context, s *mcp.Server, token string) http.Handler {
	next := protocolHandler(ctx, s)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		if r.URL.Path != "/mcp" || r.URL.RawQuery != "" {
			http.NotFound(w, r)
			return
		}
		if len(r.Header.Values("Origin")) != 0 {
			http.Error(w, "Browser access disabled", 403)
			return
		}
		auth := r.Header.Values("Authorization")
		if len(auth) != 1 || token == "" || subtle.ConstantTimeCompare([]byte(auth[0]), []byte("Bearer "+token)) != 1 {
			w.Header().Set("WWW-Authenticate", `Bearer realm="android-shell-mcp"`)
			http.Error(w, "Unauthorized", 401)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func serveHTTP(ctx context.Context, o options, b *bridge, auth *controllerAuth) error {
	if auth != nil {
		var expire context.CancelFunc
		ctx, expire = context.WithTimeout(ctx, time.Hour)
		defer expire()
	}
	tty, err := os.OpenFile("/dev/tty", os.O_RDWR, 0)
	if err != nil {
		return errors.New("http 请在手机或电脑交互式终端前台启动，需逐条确认命令")
	}
	defer tty.Close()
	if o.quick {
		if auth == nil {
			return errors.New("临时通道只支持受限协助模式")
		}
		o.port = 0 // Reserve a fresh loopback port before starting any forwarding.
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:"+strconv.Itoa(o.port))
	if err != nil {
		return err
	}
	defer listener.Close()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	input := make(chan string)
	go func() {
		defer cancel()
		defer close(input)
		lines := bufio.NewScanner(tty)
		for lines.Scan() {
			select {
			case input <- strings.TrimSpace(lines.Text()):
			case <-ctx.Done():
				return
			}
		}
	}()
	b.approve = approval(input, tty)
	var handler http.Handler
	if auth == nil {
		token := randomHex(32)
		handler = protectedHandler(ctx, newServer(o, b), token)
		fmt.Fprintf(tty, "MCP  http://%s/mcp\nAuthorization: Bearer %s\n临时令牌仅填入你信任的客户端。每条命令需要在此确认，Ctrl+C 停止并作废令牌。\n", listener.Addr(), token)
	} else {
		handler = auth.protect(protocolHandler(ctx, newAssistServer(o, b)))
		fmt.Fprintf(tty, "受限协助  %s  公钥前缀 %s\n每次操作须在手机确认，60 分钟后到期，Ctrl+C 可随时停止。\n", listener.Addr(), o.controller[:12])
	}
	srv := &http.Server{Handler: handler,

		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 120 * time.Second,
		IdleTimeout: 60 * time.Second, MaxHeaderBytes: 16 << 10}
	var tunnelDone chan error
	if o.quick {
		tunnelDone = make(chan error, 1)
		go func() {
			tunnelDone <- quickTunnel(ctx, listener.Addr().String(), tty)
			cancel()
		}()
	}
	stopped := make(chan struct{})
	go func() {
		defer close(stopped)
		<-ctx.Done()
		grace, finish := context.WithTimeout(context.Background(), 3*time.Second)
		defer finish()
		if err := srv.Shutdown(grace); err != nil {
			_ = srv.Close()
		}
	}()
	err = srv.Serve(listener)
	cancel()
	<-stopped
	if tunnelDone != nil {
		if terr := <-tunnelDone; terr != nil && !errors.Is(terr, context.Canceled) && !errors.Is(terr, context.DeadlineExceeded) {
			return terr
		}
	}
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}
