package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	amqp "github.com/rabbitmq/amqp091-go"
	core "k8s.io/api/core/v1"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/kubernetes/fake"
	k8stest "k8s.io/client-go/testing"
)

func testStore(t *testing.T) (context.Context, store) {
	t.Helper()
	url := os.Getenv("TEST_DATABASE_URL")
	if url == "" {
		t.Skip("TEST_DATABASE_URL is required for PostgreSQL integration tests")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	t.Cleanup(cancel)
	admin, err := pgxpool.New(ctx, url)
	requireOK(t, err)
	t.Cleanup(admin.Close)
	schema := fmt.Sprintf("environment_test_%d", time.Now().UnixNano())
	_, err = admin.Exec(ctx, "CREATE SCHEMA "+schema)
	requireOK(t, err)
	t.Cleanup(func() {
		_, err := admin.Exec(context.Background(), "DROP SCHEMA "+schema+" CASCADE")
		if err != nil {
			t.Error(err)
		}
	})
	config, err := pgxpool.ParseConfig(url)
	requireOK(t, err)
	config.ConnConfig.RuntimeParams["search_path"] = schema
	db, err := pgxpool.NewWithConfig(ctx, config)
	requireOK(t, err)
	t.Cleanup(db.Close)
	s := store{db: db, timeout: time.Minute}
	requireOK(t, s.initialize(ctx, budget{CPU: 100, Memory: 64, Pods: 1, Labs: 1}))
	return ctx, s
}

func testCluster() cluster {
	api := fake.NewSimpleClientset()
	api.PrependReactor("create", "namespaces", func(action k8stest.Action) (bool, runtime.Object, error) {
		ns := action.(k8stest.CreateAction).GetObject().(*core.Namespace)
		ns.UID = types.UID(ns.Name)
		return false, nil, nil
	})
	api.PrependReactor("create", "pods", func(action k8stest.Action) (bool, runtime.Object, error) {
		pod := action.(k8stest.CreateAction).GetObject().(*core.Pod)
		pod.UID = types.UID(action.GetNamespace() + "-" + pod.Name)
		pod.Status.Phase = core.PodRunning
		pod.Status.Conditions = []core.PodCondition{{Type: core.PodReady, Status: core.ConditionTrue}}
		return false, nil, nil
	})
	return cluster{api: api, gatewayNamespace: "shawnlab-system", gatewayAccount: "terminal-gateway"}
}

func TestCommandOutcomeIsScopedAndInternal(t *testing.T) {
	ctx, store := testStore(t)
	_, err := store.db.Exec(ctx, `INSERT INTO processed_commands(command_id,environment_id,payload_hash,outcome)
		VALUES ('reset-command','lab-environment','abc','GENERATION_MISMATCH')`)
	requireOK(t, err)
	for _, test := range []struct {
		id, token string
		status    int
	}{
		{"lab-environment", "backend", http.StatusOK},
		{"lab-environment", "gateway", http.StatusUnauthorized},
		{"other-environment", "backend", http.StatusNotFound},
	} {
		request := httptest.NewRequest(http.MethodGet, "/internal/v1/environments/"+test.id+"/commands/reset-command", nil)
		request.Header.Set("Authorization", "Bearer "+test.token)
		response := httptest.NewRecorder()
		store.routes("backend", "gateway").ServeHTTP(response, request)
		if response.Code != test.status {
			t.Fatalf("status = %d, body = %q, want %d", response.Code, response.Body, test.status)
		}
		if test.status == http.StatusOK && !strings.Contains(response.Body.String(), `"outcome":"REJECTED","reason":"GENERATION_MISMATCH"`) {
			t.Fatalf("unexpected response: %s", response.Body)
		}
	}
}

const testSpec = `{"labVersionId":"v1","ttlSeconds":600,"spec":{"nodes":[{
	"name":"workstation","image":"busybox:1.37","cpuMillicores":100,"memoryMiB":64,
	"command":["/bin/sh","-c","trap 'exit 0' TERM; while :; do sleep 1 & wait $!; done"],
	"terminalEnabled":true,"shell":["/bin/sh"]
}]}}`

func envelope(id, env, key, payload string) []byte {
	return []byte(fmt.Sprintf(`{"commandId":%q,"environmentId":%q,"sessionId":%q,"type":%q,"schemaVersion":1,"payload":%s}`,
		id, env, "session-"+env, key, payload))
}

func applyTest(t *testing.T, ctx context.Context, s store, id, env, key, payload string) error {
	t.Helper()
	c, hash, err := parseCommand(envelope(id, env, key, payload), key)
	requireOK(t, err)
	return s.apply(ctx, c, hash)
}

func requireOK(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func requireStatus(t *testing.T, ctx context.Context, s store, id, want string) snapshot {
	t.Helper()
	e, err := s.readSnapshot(ctx, id)
	requireOK(t, err)
	if e.Status != want {
		t.Fatalf("%s status = %s, want %s", id, e.Status, want)
	}
	return e
}

func runJob(t *testing.T, ctx context.Context, r reconciler, id string) {
	t.Helper()
	_, err := r.db.Exec(ctx, `UPDATE reconcile_jobs SET run_after=clock_timestamp()+
		CASE WHEN environment_id=$1 THEN interval '-1 second' ELSE interval '1 hour' END`, id)
	requireOK(t, err)
	requireOK(t, r.step(ctx))
}

func TestEnvironmentLifecycle(t *testing.T) {
	ctx, s := testStore(t)
	k := testCluster()
	r := reconciler{store: s, cluster: k}
	requireOK(t, applyTest(t, ctx, s, "provision", "lab-a", provisionCommand, testSpec))
	requireOK(t, applyTest(t, ctx, s, "provision", "lab-a", provisionCommand, testSpec))
	if err := applyTest(t, ctx, s, "provision", "lab-b", provisionCommand, testSpec); !errors.Is(err, errCommandConflict) {
		t.Fatalf("conflicting command returned %v", err)
	}
	for range 3 {
		runJob(t, ctx, r, "lab-a")
	}
	first := requireStatus(t, ctx, s, "lab-a", ready)
	handler := s.routes("backend-token", "gateway-token")
	request := func(generation, token string, status int) {
		t.Helper()
		req := httptest.NewRequest("GET", "/internal/v1/environments/lab-a/nodes/workstation/terminal-target?generation="+generation, nil)
		req.Header.Set("Authorization", "Bearer "+token)
		w := httptest.NewRecorder()
		handler.ServeHTTP(w, req)
		if w.Code != status {
			t.Fatalf("target HTTP %d, want %d: %s", w.Code, status, w.Body.String())
		}
		if status == http.StatusOK {
			var body struct {
				Target target `json:"target"`
			}
			requireOK(t, json.Unmarshal(w.Body.Bytes(), &body))
			if body.Target.Namespace == "" || body.Target.PodUID == "" || len(body.Target.Shell) != 1 {
				t.Fatalf("incomplete target %+v", body.Target)
			}
		}
	}
	request("1", "gateway-token", http.StatusOK)
	request("1", "backend-token", http.StatusUnauthorized)
	metrics := httptest.NewRequest("GET", "/metrics", nil)
	metrics.Header.Set("Authorization", "Bearer backend-token")
	record := httptest.NewRecorder()
	handler.ServeHTTP(record, metrics)
	if record.Code != http.StatusOK || !strings.Contains(record.Body.String(), "shawnlab_environment_active 1\n") {
		t.Fatalf("unexpected metrics response: %d %s", record.Code, record.Body.String())
	}
	requireOK(t, applyTest(t, ctx, s, "provision-b", "lab-b", provisionCommand, testSpec))
	runJob(t, ctx, r, "lab-b")
	requireStatus(t, ctx, s, "lab-b", requested)

	requireOK(t, applyTest(t, ctx, s, "reset", "lab-a", resetCommand, `{"expectedGeneration":1}`))
	request("1", "gateway-token", http.StatusConflict)
	for range 4 {
		runJob(t, ctx, r, "lab-a")
	}
	second := requireStatus(t, ctx, s, "lab-a", ready)
	if second.Generation != 2 || !second.ExpiresAt.Equal(*first.ExpiresAt) {
		t.Fatalf("reset changed TTL or did not increment generation: %+v", second)
	}
	request("1", "gateway-token", http.StatusConflict)
	request("2", "gateway-token", http.StatusOK)
	requireOK(t, applyTest(t, ctx, s, "reset-again", "lab-a", resetCommand, `{"expectedGeneration":2}`))
	_, err := s.db.Exec(ctx, `UPDATE environments SET expires_at=clock_timestamp()-interval '1 second' WHERE id='lab-a'`)
	requireOK(t, err)
	request("2", "gateway-token", http.StatusGone)
	runJob(t, ctx, r, "lab-a")
	requireStatus(t, ctx, s, "lab-a", terminating)
	for range 2 {
		runJob(t, ctx, r, "lab-a")
	}
	if e := requireStatus(t, ctx, s, "lab-a", terminated); e.Generation != 2 {
		t.Fatalf("expiry provisioned a new generation: %+v", e)
	}
	request("2", "gateway-token", http.StatusGone)
	runJob(t, ctx, r, "lab-b")
	requireStatus(t, ctx, s, "lab-b", provisioning)

	requireOK(t, applyTest(t, ctx, s, "terminate-first", "lab-c", terminateCommand, `{}`))
	requireOK(t, applyTest(t, ctx, s, "late-provision", "lab-c", provisionCommand, testSpec))
	requireStatus(t, ctx, s, "lab-c", terminated)
	var reason string
	requireOK(t, s.db.QueryRow(ctx, `SELECT outcome FROM processed_commands WHERE command_id='late-provision'`).Scan(&reason))
	if reason != "ENVIRONMENT_ALREADY_EXISTS" {
		t.Fatalf("late provision outcome = %s", reason)
	}
}

func TestLostTargetAndNamespaceFinalizer(t *testing.T) {
	ctx, s := testStore(t)
	k := testCluster()
	r := reconciler{store: s, cluster: k}
	requireOK(t, applyTest(t, ctx, s, "provision", "lab-a", provisionCommand, testSpec))
	for range 3 {
		runJob(t, ctx, r, "lab-a")
	}
	nsName := namespaceFor("lab-a", 1)
	requireOK(t, k.api.CoreV1().Pods(nsName).Delete(ctx, "workstation", meta.DeleteOptions{}))
	runJob(t, ctx, r, "lab-a")
	requireStatus(t, ctx, s, "lab-a", failed)
	runJob(t, ctx, r, "lab-a")
	ns, err := k.api.CoreV1().Namespaces().Get(ctx, nsName, meta.GetOptions{})
	requireOK(t, err)
	now := meta.Now()
	ns.DeletionTimestamp = &now
	_, err = k.api.CoreV1().Namespaces().Update(ctx, ns, meta.UpdateOptions{})
	requireOK(t, err)
	runJob(t, ctx, r, "lab-a")
	requireStatus(t, ctx, s, "lab-a", terminating)
	var held bool
	requireOK(t, s.db.QueryRow(ctx, `SELECT released_at IS NULL FROM resource_reservations
		WHERE environment_id='lab-a'`).Scan(&held))
	if !held {
		t.Fatal("reservation released while namespace still exists")
	}
}

func TestTerminateWinsOverInFlightProvision(t *testing.T) {
	ctx, s := testStore(t)
	k := testCluster()
	r := reconciler{store: s, cluster: k}
	requireOK(t, applyTest(t, ctx, s, "provision", "lab-a", provisionCommand, testSpec))
	runJob(t, ctx, r, "lab-a")
	runJob(t, ctx, r, "lab-a")

	conn, err := s.db.Acquire(ctx)
	requireOK(t, err)
	defer conn.Release()
	e, err := r.readJob(ctx, conn)
	requireOK(t, err)
	nodes, err := k.provision(ctx, e)
	requireOK(t, err)
	if len(nodes) != 1 {
		t.Fatal("test workload did not become ready")
	}
	requireOK(t, applyTest(t, ctx, s, "terminate", "lab-a", terminateCommand, "{}"))
	requireOK(t, r.finish(ctx, conn, e, stepResult{nodes: nodes}))
	requireStatus(t, ctx, s, "lab-a", terminating)
	var written int
	requireOK(t, s.db.QueryRow(ctx, `SELECT count(*) FROM environment_nodes WHERE environment_id='lab-a'`).Scan(&written))
	if written != 0 {
		t.Fatal("stale provision published terminal targets")
	}
}

func TestRabbitDeliveryAndOutbox(t *testing.T) {
	url := os.Getenv("TEST_RABBITMQ_URL")
	if url == "" {
		t.Skip("TEST_RABBITMQ_URL must point to a dedicated integration-test broker or vhost")
	}
	ctx, s := testStore(t)
	conn, err := dialRabbit(url)
	requireOK(t, err)
	defer conn.Close()
	ch, err := conn.Channel()
	requireOK(t, err)
	requireOK(t, rabbitTopology(ch))
	consumer, err := conn.Channel()
	requireOK(t, err)
	consumerCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- s.consume(consumerCtx, consumer) }()
	msg := amqp.Publishing{Body: envelope("terminate-first", "lab-rabbit", terminateCommand, "{}")}
	requireOK(t, ch.Publish(commandExchange, terminateCommand, true, false, msg))
	deadline := time.Now().Add(5 * time.Second)
	for {
		var count int
		requireOK(t, s.db.QueryRow(ctx, `SELECT count(*) FROM outbox_events`).Scan(&count))
		if count == 1 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("command was not committed")
		}
		time.Sleep(20 * time.Millisecond)
	}
	requireOK(t, ch.Confirm(false))
	returned := ch.NotifyReturn(make(chan amqp.Return, 1))
	sent, err := s.publishEvent(ctx, ch, returned)
	requireOK(t, err)
	if !sent {
		t.Fatal("outbox did not publish")
	}
	event, ok, err := ch.Get(backendEventQueue, true)
	requireOK(t, err)
	if !ok || event.Type != "environment.terminated" || !strings.Contains(string(event.Body), "lab-rabbit") {
		t.Fatalf("unexpected lifecycle event: %s", event.Body)
	}
	var published bool
	requireOK(t, s.db.QueryRow(ctx, `SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=$1::uuid`,
		event.MessageId).Scan(&published))
	if !published {
		t.Fatal("confirmed event was not marked published")
	}
	cancel()
	requireOK(t, <-done)
}
