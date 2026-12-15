package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"
)

type config struct {
	databaseURL, rabbitURL, address, kubeconfig string
	backendToken, gatewayToken                  string
	gatewayNamespace, gatewayAccount            string
	capacity                                    budget
	provisionTimeout                            time.Duration
}

func env(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

func readConfig() (config, error) {
	c := config{
		databaseURL:      os.Getenv("DATABASE_URL"),
		rabbitURL:        os.Getenv("RABBITMQ_URL"),
		address:          env("HTTP_ADDR", ":8081"),
		kubeconfig:       os.Getenv("KUBECONFIG"),
		backendToken:     os.Getenv("BACKEND_API_TOKEN"),
		gatewayToken:     os.Getenv("GATEWAY_API_TOKEN"),
		gatewayNamespace: env("GATEWAY_NAMESPACE", "shawnlab-system"),
		gatewayAccount:   env("GATEWAY_SERVICE_ACCOUNT", "terminal-gateway"),
	}
	if c.databaseURL == "" || c.rabbitURL == "" {
		return c, errors.New("DATABASE_URL and RABBITMQ_URL are required")
	}
	if len(c.backendToken) < 32 || len(c.gatewayToken) < 32 || c.backendToken == c.gatewayToken {
		return c, errors.New("BACKEND_API_TOKEN and GATEWAY_API_TOKEN must be distinct and at least 32 bytes")
	}
	if len(validation.IsDNS1123Label(c.gatewayNamespace)) != 0 || len(validation.IsDNS1123Subdomain(c.gatewayAccount)) != 0 {
		return c, errors.New("invalid Gateway namespace or ServiceAccount")
	}
	for _, field := range []struct {
		name string
		dst  *int64
	}{
		{"CAPACITY_CPU_MILLICORES", &c.capacity.CPU},
		{"CAPACITY_MEMORY_MIB", &c.capacity.Memory},
		{"CAPACITY_PODS", &c.capacity.Pods},
		{"CAPACITY_ENVIRONMENTS", &c.capacity.Labs},
	} {
		value, err := strconv.ParseInt(os.Getenv(field.name), 10, 32)
		if err != nil || value <= 0 {
			return c, fmt.Errorf("%s must be a positive integer", field.name)
		}
		*field.dst = value
	}
	var err error
	c.provisionTimeout, err = time.ParseDuration(env("PROVISION_TIMEOUT", "5m"))
	if err != nil || c.provisionTimeout < time.Second || c.provisionTimeout > 24*time.Hour {
		return c, errors.New("PROVISION_TIMEOUT must be between 1s and 24h")
	}
	return c, nil
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if err := run(ctx); err != nil {
		slog.Error("environment service stopped", "error", err)
		os.Exit(1)
	}
}

func run(ctx context.Context) error {
	c, err := readConfig()
	if err != nil {
		return err
	}
	var kube *rest.Config
	if c.kubeconfig == "" {
		kube, err = rest.InClusterConfig()
	} else {
		kube, err = clientcmd.BuildConfigFromFlags("", c.kubeconfig)
	}
	if err != nil {
		return fmt.Errorf("load Kubernetes configuration: %w", err)
	}
	kube.Timeout = 7 * time.Second
	api, err := kubernetes.NewForConfig(kube)
	if err != nil {
		return fmt.Errorf("create Kubernetes client: %w", err)
	}
	dbConfig, err := pgxpool.ParseConfig(c.databaseURL)
	if err != nil {
		return errors.New("invalid DATABASE_URL")
	}
	dbConfig.MaxConns = 12
	db, err := pgxpool.NewWithConfig(ctx, dbConfig)
	if err != nil {
		return errors.New("create PostgreSQL connection pool")
	}
	defer db.Close()
	s := store{db: db, timeout: c.provisionTimeout}
	startup, cancel := context.WithTimeout(ctx, 15*time.Second)
	err = s.initialize(startup, c.capacity)
	cancel()
	if err != nil {
		return fmt.Errorf("initialize environment schema: %w", err)
	}
	k := cluster{api: api, gatewayNamespace: c.gatewayNamespace, gatewayAccount: c.gatewayAccount}
	r := reconciler{store: s, cluster: k}
	server := &http.Server{
		Addr: c.address, Handler: http.TimeoutHandler(s.routes(c.backendToken, c.gatewayToken),
			5*time.Second, `{"code":"REQUEST_TIMEOUT"}`),
		ReadHeaderTimeout: 5 * time.Second,
		WriteTimeout:      8 * time.Second,
		IdleTimeout:       30 * time.Second,
	}
	ctx, stop := context.WithCancel(ctx)
	defer stop()
	var wg sync.WaitGroup
	wg.Go(func() { r.run(ctx) })
	wg.Go(func() { rabbitLoop(ctx, c.rabbitURL, s.consume) })
	wg.Go(func() { rabbitLoop(ctx, c.rabbitURL, s.relay) })
	wg.Go(func() {
		tick := time.NewTicker(30 * time.Second)
		defer tick.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-tick.C:
				sweep, cancel := context.WithTimeout(ctx, 10*time.Second)
				if err := k.sweepOrphans(sweep, s); err != nil && ctx.Err() == nil {
					slog.Error("namespace sweep failed", "error", err)
				}
				cancel()
			}
		}
	})
	httpErr := make(chan error, 1)
	go func() { httpErr <- server.ListenAndServe() }()
	slog.Info("environment service listening", "address", c.address)
	select {
	case err = <-httpErr:
	case <-ctx.Done():
	}
	stop()
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	shutdownErr := server.Shutdown(shutdown)
	wg.Wait()
	if errors.Is(err, http.ErrServerClosed) {
		err = nil
	}
	return errors.Join(err, shutdownErr)
}
