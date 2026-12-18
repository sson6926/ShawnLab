package main

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"reflect"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
)

const (
	maxControl = 8192
	chunkBytes = 16 * 1024
)

type active struct {
	grant
	cancel context.CancelCauseFunc
	wake   chan struct{}
}

type gateway struct {
	root           context.Context
	key            ed25519.PublicKey
	origins        map[string]bool
	authority      authority
	executor       terminalExecutor
	slots          chan struct{}
	draining       atomic.Bool
	opened         atomic.Uint64
	closed         atomic.Uint64
	metricsToken   string
	validation     http.HandlerFunc
	fileValidation http.HandlerFunc
	mu             sync.Mutex
	active         map[string]active

	revalidate time.Duration
	idle       time.Duration
}

func (g *gateway) routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /livez", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(200) })
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, _ *http.Request) {
		if g.draining.Load() {
			w.WriteHeader(503)
			return
		}
		w.WriteHeader(200)
	})
	mux.HandleFunc("GET /ws/v1/terminal", g.serve)
	if g.validation != nil {
		mux.HandleFunc("POST /internal/v1/validation/answer-file", g.validation)
	}
	if g.fileValidation != nil {
		mux.HandleFunc("POST /internal/v1/validation/file-text-equals", g.fileValidation)
	}
	if g.metricsToken != "" {
		token := sha256.Sum256([]byte("Bearer " + g.metricsToken))
		mux.HandleFunc("GET /metrics", func(w http.ResponseWriter, r *http.Request) {
			header := sha256.Sum256([]byte(r.Header.Get("Authorization")))
			if subtle.ConstantTimeCompare(token[:], header[:]) != 1 {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			w.Header().Set("Content-Type", "text/plain; version=0.0.4")
			fmt.Fprintf(w, "# TYPE terminal_gateway_open_sockets gauge\nterminal_gateway_open_sockets %d\n"+
				"# TYPE terminal_gateway_connected_total counter\nterminal_gateway_connected_total %d\n"+
				"# TYPE terminal_gateway_completed_total counter\nterminal_gateway_completed_total %d\n",
				len(g.slots), g.opened.Load(), g.closed.Load())
		})
	}
	return mux
}

func (g *gateway) register(id string, entry active) bool {
	g.mu.Lock()
	defer g.mu.Unlock()
	var user, environment, node int
	for _, current := range g.active {
		if entry.User == current.User {
			user++
		}
		if entry.Environment == current.Environment {
			environment++
			if entry.Node == current.Node {
				node++
			}
		}
	}
	if user >= 5 || environment >= 5 || node >= 3 || g.draining.Load() {
		return false
	}
	g.active[id] = entry
	return true
}

func (g *gateway) unregister(id string) {
	g.mu.Lock()
	delete(g.active, id)
	g.mu.Unlock()
}

func (g *gateway) serve(w http.ResponseWriter, r *http.Request) {
	if !g.origins[r.Header.Get("Origin")] {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	if g.draining.Load() {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	select {
	case g.slots <- struct{}{}:
		defer func() { <-g.slots }()
	default:
		w.WriteHeader(http.StatusTooManyRequests)
		return
	}
	upgrader := websocket.Upgrader{HandshakeTimeout: 5 * time.Second, CheckOrigin: func(*http.Request) bool { return true }}
	ws, err := upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer ws.Close()
	ws.SetReadLimit(maxControl)
	_ = ws.SetReadDeadline(time.Now().Add(5 * time.Second))
	kind, raw, err := ws.ReadMessage()
	var auth control
	if err != nil || kind != websocket.TextMessage || json.Unmarshal(raw, &auth) != nil ||
		auth.Type != "auth" || !auth.validSize() {
		closeSocket(ws, "INVALID_TICKET")
		return
	}
	claims, err := verifyTicket(g.key, auth.Ticket)
	if err != nil {
		closeSocket(ws, err.Error())
		return
	}
	ctx, cancel := context.WithCancelCause(g.root)
	defer cancel(nil)
	var random [16]byte
	if _, err := rand.Read(random[:]); err != nil {
		closeSocket(ws, "INTERNAL_ERROR")
		return
	}
	id := hex.EncodeToString(random[:])
	wake := make(chan struct{}, 1)
	if !g.register(id, active{grant: claims, cancel: cancel, wake: wake}) {
		closeSocket(ws, "CONNECTION_LIMIT_EXCEEDED")
		return
	}
	defer g.unregister(id)
	defer g.closed.Add(1)

	if err = g.authority.check(ctx, claims, true); err == nil {
		var dst resolved
		if dst, err = g.authority.resolve(ctx, claims); err == nil {
			err = g.runTerminal(ctx, cancel, ws, id, claims, dst, auth, wake)
		}
	}
	if cause := context.Cause(ctx); cause != nil {
		err = cause
	}
	reason := "PROCESS_EXITED"
	if err != nil {
		reason = err.Error()
	}
	cancel(err)
	slog.Info("terminal closed", "connection", id, "environment", claims.Environment, "generation", claims.Generation, "reason", reason)
	closeSocket(ws, reason)
}

type control struct {
	Type   string `json:"type"`
	Ticket string `json:"ticket,omitempty"`
	Cols   uint16 `json:"cols,omitempty"`
	Rows   uint16 `json:"rows,omitempty"`
}

func (c control) validSize() bool {
	return c.Cols > 0 && c.Cols <= 500 && c.Rows > 0 && c.Rows <= 300
}

func (g *gateway) runTerminal(ctx context.Context, cancel context.CancelCauseFunc, ws *websocket.Conn,
	id string, claims grant, dst resolved, auth control, wake <-chan struct{}) error {
	if ctx.Err() != nil {
		return context.Cause(ctx)
	}
	timer := time.AfterFunc(time.Until(dst.ExpiresAt), func() { cancel(errors.New("ENVIRONMENT_EXPIRED")) })
	defer timer.Stop()
	available := make(chan struct{})
	input := make(chan []byte, 4)
	output := make(chan []byte, 8)
	resize := newSizes(ctx, auth)
	var enabled atomic.Bool
	var activity atomic.Int64
	activity.Store(time.Now().UnixNano())
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		if err := readTerminal(ws, input, resize, &enabled, &activity); err != nil {
			cancel(err)
		}
	}()
	execDone := make(chan error, 1)
	go func() {
		execDone <- g.executor.stream(ctx, dst.Target, &channelReader{ctx: ctx, input: input},
			channelWriter{ctx: ctx, cancel: cancel, output: output, available: available}, resize)
	}()
	connectDeadline := time.NewTimer(15 * time.Second)
	defer connectDeadline.Stop()

	select {
	case <-resize.ready:
	case err := <-execDone:
		if err == nil {
			return errors.New("PROCESS_EXITED")
		}
		return err
	case <-connectDeadline.C:
		return errors.New("EXEC_TIMEOUT")
	case <-ctx.Done():
		return context.Cause(ctx)
	}
	if err := g.refresh(ctx, claims, dst); err != nil {
		return err
	}
	if ctx.Err() != nil || !time.Now().Before(dst.ExpiresAt) {
		return errors.New("ENVIRONMENT_EXPIRED")
	}
	enabled.Store(true)
	if err := writeJSON(ws, map[string]any{
		"type": "connected", "connectionId": id, "environmentId": claims.Environment,
		"generation": claims.Generation, "node": claims.Node, "expiresAt": dst.ExpiresAt,
	}); err != nil {
		return errors.New("SLOW_CONSUMER")
	}
	g.opened.Add(1)
	close(available)
	go g.monitor(ctx, cancel, claims, dst, &activity, wake)
	ping := time.NewTicker(20 * time.Second)
	defer ping.Stop()
	for {
		if ctx.Err() != nil {
			return context.Cause(ctx)
		}
		select {
		case <-ctx.Done():
			return context.Cause(ctx)
		case <-readDone:
			return context.Cause(ctx)
		case err := <-execDone:
			if err == nil && ctx.Err() == nil {
				return flushOutput(ctx, ws, output)
			}
			return err
		case chunk := <-output:
			if ctx.Err() == nil && writeOutput(ws, chunk) != nil {
				return errors.New("SLOW_CONSUMER")
			}
		case <-ping.C:
			if ws.WriteControl(websocket.PingMessage, nil, time.Now().Add(time.Second)) != nil {
				return errors.New("CLIENT_DISCONNECTED")
			}
		}
	}
}

func (g *gateway) refresh(ctx context.Context, claims grant, original resolved) error {
	if err := g.authority.check(ctx, claims, false); err != nil {
		return err
	}
	next, err := g.authority.resolve(ctx, claims)
	if err != nil {
		if err.Error() == "GENERATION_MISMATCH" || err.Error() == "ENVIRONMENT_NOT_READY" {
			return errors.New("ENVIRONMENT_RESET")
		}
		return err
	}
	if next.Revision < original.Revision || !reflect.DeepEqual(next.Target, original.Target) {
		return errors.New("TARGET_UNAVAILABLE")
	}
	return nil
}

func (g *gateway) monitor(ctx context.Context, cancel context.CancelCauseFunc, claims grant,
	dst resolved, activity *atomic.Int64, wake <-chan struct{}) {
	recheck := time.NewTicker(g.revalidate)
	defer recheck.Stop()
	idle := time.NewTicker(time.Second)
	defer idle.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-wake:
		case <-recheck.C:
		case <-idle.C:
			if time.Since(time.Unix(0, activity.Load())) >= g.idle {
				cancel(errors.New("IDLE_TIMEOUT"))
				return
			}
			continue
		}
		if err := g.refresh(ctx, claims, dst); err != nil {
			cancel(err)
			return
		}
	}
}

func readTerminal(ws *websocket.Conn, input chan<- []byte, resize *sizes, enabled *atomic.Bool, activity *atomic.Int64) error {
	ws.SetReadLimit(chunkBytes)
	_ = ws.SetReadDeadline(time.Now().Add(60 * time.Second))
	ws.SetPongHandler(func(string) error { return ws.SetReadDeadline(time.Now().Add(60 * time.Second)) })
	for {
		kind, data, err := ws.ReadMessage()
		if err != nil {
			return errors.New("CLIENT_DISCONNECTED")
		}
		switch kind {
		case websocket.BinaryMessage:
			if !enabled.Load() {
				return errors.New("INVALID_MESSAGE")
			}
			if len(data) == 0 {
				continue
			}
			activity.Store(time.Now().UnixNano())
			select {
			case input <- data:
			default:
				return errors.New("INPUT_BUFFER_FULL")
			}
		case websocket.TextMessage:
			var message control
			if len(data) > maxControl || json.Unmarshal(data, &message) != nil ||
				message.Type != "resize" || !message.validSize() {
				return errors.New("INVALID_MESSAGE")
			}
			resize.set(message.Cols, message.Rows)
		}
	}
}

func writeJSON(ws *websocket.Conn, value any) error {
	_ = ws.SetWriteDeadline(time.Now().Add(time.Second))
	return ws.WriteJSON(value)
}

func writeOutput(ws *websocket.Conn, chunk []byte) error {
	_ = ws.SetWriteDeadline(time.Now().Add(5 * time.Second))
	return ws.WriteMessage(websocket.BinaryMessage, chunk)
}

func flushOutput(ctx context.Context, ws *websocket.Conn, output <-chan []byte) error {
	for {
		if ctx.Err() != nil {
			return context.Cause(ctx)
		}
		select {
		case chunk := <-output:
			if writeOutput(ws, chunk) != nil {
				return errors.New("SLOW_CONSUMER")
			}
		default:
			return nil
		}
	}
}

func closeSocket(ws *websocket.Conn, reason string) {
	switch reason {
	case "CLIENT_DISCONNECTED":
		return
	}
	code := map[string]int{
		"INVALID_TICKET": 4401, "TICKET_REJECTED": 4401, "ACCESS_REVOKED": 4403,
		"ENVIRONMENT_EXPIRED": 4408, "ENVIRONMENT_RESET": 4409, "CONNECTION_LIMIT_EXCEEDED": 4429,
		"SERVER_SHUTDOWN": 1012, "PROCESS_EXITED": 1000,
	}[reason]
	if code == 0 {
		code = 1011
	}
	retry := reason != "ACCESS_REVOKED" && reason != "ENVIRONMENT_EXPIRED" && reason != "ENVIRONMENT_TERMINATED"
	_ = writeJSON(ws, map[string]any{"type": "closed", "reason": reason, "reconnectable": retry})
	_ = ws.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, reason), time.Now().Add(time.Second))
}

type channelReader struct {
	ctx     context.Context
	input   <-chan []byte
	pending []byte
}

func (r *channelReader) Read(p []byte) (int, error) {
	if r.ctx.Err() != nil {
		return 0, io.EOF
	}
	if len(r.pending) == 0 {
		select {
		case r.pending = <-r.input:
		case <-r.ctx.Done():
			return 0, io.EOF
		}
	}
	n := copy(p, r.pending)
	r.pending = r.pending[n:]
	return n, nil
}

type channelWriter struct {
	ctx       context.Context
	cancel    context.CancelCauseFunc
	output    chan<- []byte
	available <-chan struct{}
}

func (w channelWriter) Write(p []byte) (int, error) {
	select {
	case <-w.available:
	case <-w.ctx.Done():
		return 0, w.ctx.Err()
	}
	for written := 0; ; {
		if written == len(p) {
			return written, nil
		}
		end := min(written+chunkBytes, len(p))
		chunk := append([]byte(nil), p[written:end]...)
		timer := time.NewTimer(5 * time.Second)
		select {
		case w.output <- chunk:
			timer.Stop()
			written = end
		case <-timer.C:
			err := errors.New("SLOW_CONSUMER")
			w.cancel(err)
			return written, err
		case <-w.ctx.Done():
			timer.Stop()
			return written, w.ctx.Err()
		}
	}
}
