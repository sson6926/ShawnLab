package main

import (
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/gorilla/websocket"
	amqp "github.com/rabbitmq/amqp091-go"
)

type testAuthority struct {
	target    resolved
	changed   *resolved
	lookups   atomic.Int32
	consumed  atomic.Bool
	revoked   atomic.Bool
	resolving chan struct{}
}

func (a *testAuthority) check(_ context.Context, _ grant, consume bool) error {
	if a.revoked.Load() {
		return errors.New("ACCESS_REVOKED")
	}
	if consume && !a.consumed.CompareAndSwap(false, true) {
		return errors.New("TICKET_REJECTED")
	}
	return nil
}

func (a *testAuthority) resolve(ctx context.Context, _ grant) (resolved, error) {
	if a.resolving != nil {
		close(a.resolving)
		<-ctx.Done()
		return resolved{}, ctx.Err()
	}
	if a.lookups.Add(1) > 1 && a.changed != nil {
		return *a.changed, nil
	}
	return a.target, nil
}

type executorFunc func(context.Context, target, io.Reader, io.Writer, *sizes) error

func (f executorFunc) stream(ctx context.Context, dst target, input io.Reader, output io.Writer, q *sizes) error {
	return f(ctx, dst, input, output, q)
}

func fixture(t *testing.T, a *testAuthority, exec terminalExecutor) (*gateway, string, string) {
	t.Helper()
	public, private, err := ed25519.GenerateKey(nil)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	t.Cleanup(cancel)
	g := &gateway{root: ctx, key: public, origins: map[string]bool{"https://lab.test": true},
		authority: a, executor: exec, slots: make(chan struct{}, 8), active: make(map[string]active),
		revalidate: 40 * time.Millisecond, idle: time.Minute}
	server := httptest.NewServer(g.routes())
	t.Cleanup(server.Close)
	claims := ticketClaims{RegisteredClaims: jwt.RegisteredClaims{Issuer: "shawnlab-business",
		Audience: jwt.ClaimStrings{"terminal-gateway"}, ID: "ticket", Subject: "user",
		IssuedAt: jwt.NewNumericDate(time.Now()), ExpiresAt: jwt.NewNumericDate(time.Now().Add(30 * time.Second))},
		Session: "session", Environment: "env", Generation: 1, Node: "workstation"}
	token, err := jwt.NewWithClaims(jwt.SigningMethodEdDSA, claims).SignedString(private)
	if err != nil {
		t.Fatal(err)
	}
	return g, "ws" + strings.TrimPrefix(server.URL, "http") + "/ws/v1/terminal", token
}

func connect(t *testing.T, address, token string) *websocket.Conn {
	t.Helper()
	ws, _, err := websocket.DefaultDialer.Dial(address, http.Header{"Origin": {"https://lab.test"}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ws.Close() })
	_ = ws.SetReadDeadline(time.Now().Add(10 * time.Second))
	if err := ws.WriteJSON(control{Type: "auth", Ticket: token, Cols: 80, Rows: 24}); err != nil {
		t.Fatal(err)
	}
	return ws
}

func requireControl(t *testing.T, ws *websocket.Conn, kind, reason string) {
	t.Helper()
	var message struct{ Type, Reason string }
	if err := ws.ReadJSON(&message); err != nil || message.Type != kind || message.Reason != reason {
		t.Fatalf("message = %+v, error = %v, want %s %s", message, err, kind, reason)
	}
}

func TestStreamResizeReplayAndRevoke(t *testing.T) {
	a := &testAuthority{target: resolved{ExpiresAt: time.Now().Add(time.Minute)}}
	_, address, token := fixture(t, a, executorFunc(func(ctx context.Context, _ target, in io.Reader, out io.Writer, q *sizes) error {
		ok := q.Next()
		if ok == nil || ok.Width != 80 || ok.Height != 24 {
			return errors.New("BAD_INITIAL_SIZE")
		}
		buf := make([]byte, 2)
		if _, err := io.ReadFull(in, buf); err != nil {
			return err
		}
		updated := q.Next()
		if updated == nil || updated.Width != 100 || updated.Height != 45 {
			return errors.New("BAD_RESIZE")
		}
		if _, err := out.Write(buf); err != nil {
			return err
		}
		<-ctx.Done()
		return ctx.Err()
	}))
	ws := connect(t, address, token)
	requireControl(t, ws, "connected", "")
	if err := ws.WriteJSON(control{Type: "resize", Cols: 100, Rows: 45}); err != nil {
		t.Fatal(err)
	}
	if err := ws.WriteMessage(websocket.BinaryMessage, []byte("ok")); err != nil {
		t.Fatal(err)
	}
	kind, data, err := ws.ReadMessage()
	if kind != websocket.BinaryMessage || string(data) != "ok" || err != nil {
		t.Fatalf("output = %d %q %v", kind, data, err)
	}
	replay := connect(t, address, token)
	requireControl(t, replay, "closed", "TICKET_REJECTED")
	a.revoked.Store(true)
	requireControl(t, ws, "closed", "ACCESS_REVOKED")
}

func TestResetWhileResolving(t *testing.T) {
	a := &testAuthority{resolving: make(chan struct{})}
	var opened atomic.Bool
	g, address, token := fixture(t, a, executorFunc(func(context.Context, target, io.Reader, io.Writer, *sizes) error {
		opened.Store(true)
		return nil
	}))
	ws := connect(t, address, token)
	select {
	case <-a.resolving:
	case <-time.After(3 * time.Second):
		t.Fatal("lookup did not start")
	}
	var event lifecycleEvent
	_ = json.Unmarshal([]byte(`{"eventVersion":1,"eventType":"environment.resetting","environmentId":"env","generation":1}`), &event)
	g.invalidate(event)
	requireControl(t, ws, "closed", "ENVIRONMENT_RESET")
	if opened.Load() {
		t.Fatal("exec opened after invalidation")
	}
}

func TestTargetChangeAfterPTYStartsWithholdsShellOutput(t *testing.T) {
	original := resolved{ExpiresAt: time.Now().Add(time.Minute), Target: target{UID: "original-pod"}}
	replacement := original
	replacement.Target.UID = "replacement-pod"
	a := &testAuthority{target: original, changed: &replacement}
	_, address, token := fixture(t, a, executorFunc(func(_ context.Context, _ target, _ io.Reader, out io.Writer, q *sizes) error {
		_ = q.Next()
		_, err := io.WriteString(out, "early shell output")
		return err
	}))
	ws := connect(t, address, token)
	requireControl(t, ws, "closed", "TARGET_UNAVAILABLE")
}

func TestLocalExpiration(t *testing.T) {
	a := &testAuthority{target: resolved{ExpiresAt: time.Now().Add(400 * time.Millisecond)}}
	_, address, token := fixture(t, a, executorFunc(func(ctx context.Context, _ target, _ io.Reader, _ io.Writer, q *sizes) error {
		_ = q.Next()
		<-ctx.Done()
		return ctx.Err()
	}))
	ws := connect(t, address, token)
	requireControl(t, ws, "connected", "")
	requireControl(t, ws, "closed", "ENVIRONMENT_EXPIRED")
}

func TestRabbitResetEvent(t *testing.T) {
	url := os.Getenv("TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("requires a disposable RabbitMQ broker or vhost")
	}
	a := &testAuthority{target: resolved{ExpiresAt: time.Now().Add(time.Minute)}}
	g, address, token := fixture(t, a, executorFunc(func(ctx context.Context, _ target, _ io.Reader, _ io.Writer, q *sizes) error {
		_ = q.Next()
		<-ctx.Done()
		return ctx.Err()
	}))
	go g.events(g.root, url)
	ws := connect(t, address, token)
	requireControl(t, ws, "connected", "")
	conn, err := amqp.Dial(url)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	channel, err := conn.Channel()
	if err != nil {
		t.Fatal(err)
	}
	const exchange = "shawnlab.environment.lifecycle"
	if err := channel.ExchangeDeclare(exchange, "topic", true, false, false, false, nil); err != nil {
		t.Fatal(err)
	}
	if err := channel.Confirm(false); err != nil {
		t.Fatal(err)
	}
	returned := channel.NotifyReturn(make(chan amqp.Return, 1))
	wait, cancel := context.WithTimeout(t.Context(), 4*time.Second)
	defer cancel()
	for {
		confirm, err := channel.PublishWithDeferredConfirm(exchange, "environment.resetting", true, false, amqp.Publishing{
			Body: []byte(`{"eventVersion":1,"eventType":"environment.resetting","environmentId":"env","generation":1}`),
		})
		if err != nil {
			t.Fatal(err)
		}
		ack, err := confirm.WaitContext(wait)
		if err != nil || !ack {
			t.Fatalf("lifecycle publish was not acknowledged: %v", err)
		}
		select {
		case <-returned:
			time.Sleep(25 * time.Millisecond)
			continue
		default:
		}
		break
	}
	requireControl(t, ws, "closed", "ENVIRONMENT_RESET")
}
