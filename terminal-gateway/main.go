package main

import (
	"context"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"
)

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		slog.Error("terminal gateway stopped", "error", err)
		os.Exit(1)
	}
}

func run(signalContext context.Context) error {
	pemBytes, err := os.ReadFile(os.Getenv("TICKET_PUBLIC_KEY"))
	if err != nil {
		return errors.New("cannot read TICKET_PUBLIC_KEY")
	}
	block, _ := pem.Decode(pemBytes)
	if block == nil {
		return errors.New("TICKET_PUBLIC_KEY must contain a PEM public key")
	}
	raw, err := x509.ParsePKIXPublicKey(block.Bytes)
	key, ok := raw.(ed25519.PublicKey)
	if err != nil || !ok {
		return errors.New("TICKET_PUBLIC_KEY must be an Ed25519 public key")
	}
	origins := make(map[string]bool)
	addr := os.Getenv("HTTP_ADDR")
	if addr == "" {
		addr = ":8082"
	}
	localWs := os.Getenv("ALLOW_LOOPBACK_WS") == "true"
	if localWs && !strings.HasPrefix(addr, "127.0.0.1:") {
		return errors.New("ALLOW_LOOPBACK_WS requires HTTP_ADDR bound to 127.0.0.1")
	}
	for _, entry := range strings.Split(os.Getenv("ALLOWED_ORIGINS"), ",") {
		origin := strings.TrimSpace(entry)
		parsed, err := url.Parse(origin)
		if err != nil || parsed.Host == "" ||
			parsed.User != nil || parsed.Path != "" || parsed.RawQuery != "" || parsed.Fragment != "" {
			return errors.New("ALLOWED_ORIGINS must contain explicit origins")
		}
		if parsed.Scheme != "https" && !(localWs && parsed.Scheme == "http" && parsed.Hostname() == "127.0.0.1") {
			return errors.New("ALLOWED_ORIGINS must use HTTPS or an explicitly enabled HTTP loopback origin")
		}
		origins[origin] = true
	}
	limit := 100
	if value := os.Getenv("MAX_CONNECTIONS"); value != "" {
		limit, err = strconv.Atoi(value)
		if err != nil || limit < 1 || limit > 10000 {
			return errors.New("MAX_CONNECTIONS must be between 1 and 10000")
		}
	}
	var kube *rest.Config
	if path := os.Getenv("KUBECONFIG"); path != "" {
		kube, err = clientcmd.BuildConfigFromFlags("", path)
	} else {
		kube, err = rest.InClusterConfig()
	}
	if err != nil {
		return fmt.Errorf("load Kubernetes configuration: %w", err)
	}
	short := rest.CopyConfig(kube)
	short.Timeout = 3 * time.Second
	api, err := kubernetes.NewForConfig(short)
	if err != nil {
		return err
	}
	u := upstream{
		http: &http.Client{Timeout: 3 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}},
		backend:          strings.TrimRight(os.Getenv("BUSINESS_BACKEND_URL"), "/"),
		environment:      strings.TrimRight(os.Getenv("ENVIRONMENT_SERVICE_URL"), "/"),
		backendToken:     os.Getenv("BACKEND_GATEWAY_TOKEN"),
		environmentToken: os.Getenv("GATEWAY_API_TOKEN"),
	}
	for _, address := range []string{u.backend, u.environment} {
		parsed, err := url.Parse(address)
		if err != nil || (parsed.Scheme != "https" && parsed.Scheme != "http") || parsed.Host == "" || parsed.User != nil {
			return errors.New("invalid internal service URL")
		}
	}
	rabbit := os.Getenv("RABBITMQ_URL")
	if len(u.backendToken) < 32 || len(u.environmentToken) < 32 || rabbit == "" {
		return errors.New("configure service tokens and RABBITMQ_URL")
	}
	root, cancel := context.WithCancelCause(context.Background())
	defer cancel(errors.New("SERVER_SHUTDOWN"))
	g := gateway{
		root: root, key: key, origins: origins, authority: u,
		executor: kubeExecutor{config: kube, client: api}, slots: make(chan struct{}, limit),
		active: make(map[string]active), revalidate: 30 * time.Second, idle: 10 * time.Minute,
		metricsToken: os.Getenv("METRICS_TOKEN"),
	}
	if token := os.Getenv("LABS_VALIDATION_TOKEN"); token != "" {
		if len(token) < 32 {
			return errors.New("LABS_VALIDATION_TOKEN must have at least 32 bytes")
		}
		executor := kubeExecutor{config: kube, client: api}
		g.validation = answerFileHandler(token, u, executor.checkAnswerFile)
		g.fileValidation = fileTextEqualsHandler(token, u, executor.checkTextFile)
	}
	done := make(chan struct{})
	go func() {
		defer close(done)
		g.events(root, rabbit)
	}()
	server := &http.Server{Addr: addr, Handler: g.routes(), ReadHeaderTimeout: 5 * time.Second, IdleTimeout: 30 * time.Second}
	serverError := make(chan error, 1)
	go func() { serverError <- server.ListenAndServe() }()
	select {
	case err := <-serverError:
		return err
	case <-signalContext.Done():
	}
	g.draining.Store(true)
	shutdown, finish := context.WithTimeout(context.Background(), 25*time.Second)
	defer finish()
	_ = server.Shutdown(shutdown)
	waitSlots(shutdown, &g)
	cancel(errors.New("SERVER_SHUTDOWN"))
	final, finishFinal := context.WithTimeout(context.Background(), 8*time.Second)
	defer finishFinal()
	waitSlots(final, &g)
	select {
	case <-done:
	case <-final.Done():
	}
	return nil
}

func waitSlots(ctx context.Context, g *gateway) {
	tick := time.NewTicker(50 * time.Millisecond)
	defer tick.Stop()
	for len(g.slots) != 0 {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}
