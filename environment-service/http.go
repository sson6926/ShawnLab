package main

import (
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

func (s store) routes(backendToken, gatewayToken string) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /livez", func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusOK)
	})
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if err := s.db.Ping(r.Context()); err != nil {
			problem(w, http.StatusServiceUnavailable, "DATABASE_UNAVAILABLE")
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	mux.HandleFunc("GET /internal/v1/environments/{environmentId}", authorize(s.snapshotHTTP, backendToken, gatewayToken))
	mux.HandleFunc("GET /internal/v1/environments/{environmentId}/commands/{commandId}", authorize(s.commandHTTP, backendToken))
	mux.HandleFunc("GET /internal/v1/environments/{environmentId}/nodes/{node}/terminal-target", authorize(s.terminalHTTP, gatewayToken))
	mux.HandleFunc("GET /metrics", authorize(s.metricsHTTP, backendToken))
	return mux
}

func (s store) commandHTTP(w http.ResponseWriter, r *http.Request) {
	environmentID, commandID := r.PathValue("environmentId"), r.PathValue("commandId")
	if !identifier.MatchString(environmentID) || !identifier.MatchString(commandID) {
		problem(w, http.StatusBadRequest, "INVALID_COMMAND_ID")
		return
	}
	result := struct {
		CommandID   string    `json:"commandId"`
		Outcome     string    `json:"outcome"`
		Reason      string    `json:"reason,omitempty"`
		ProcessedAt time.Time `json:"processedAt"`
	}{CommandID: commandID}
	var outcome string
	err := s.db.QueryRow(r.Context(), `SELECT outcome,processed_at FROM processed_commands
		WHERE environment_id=$1 AND command_id=$2`, environmentID, commandID).Scan(&outcome, &result.ProcessedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		problem(w, http.StatusNotFound, "COMMAND_NOT_FOUND")
		return
	}
	if readError(w, err) {
		return
	}
	if outcome == "ACCEPTED" {
		result.Outcome = outcome
	} else {
		result.Outcome, result.Reason = "REJECTED", outcome
	}
	jsonResponse(w, http.StatusOK, result)
}

func (s store) metricsHTTP(w http.ResponseWriter, r *http.Request) {
	var active, pending, outbox, heldCPU, heldMemory, heldPods, heldLabs int64
	var oldest float64
	err := s.db.QueryRow(r.Context(), `
		SELECT
			(SELECT count(*) FROM environments WHERE status='READY' AND expires_at>clock_timestamp()),
			(SELECT count(*) FROM reconcile_jobs j JOIN environments e ON e.id=j.environment_id
				WHERE e.status<>'READY'),
			(SELECT count(*) FROM outbox_events WHERE published_at IS NULL),
			COALESCE((SELECT extract(epoch FROM clock_timestamp()-min(e.updated_at))
				FROM reconcile_jobs j JOIN environments e ON e.id=j.environment_id WHERE e.status<>'READY'),0),
			COALESCE(sum(cpu),0), COALESCE(sum(memory),0), COALESCE(sum(pods),0), COALESCE(sum(labs),0)
		FROM resource_reservations WHERE released_at IS NULL`).
		Scan(&active, &pending, &outbox, &oldest, &heldCPU, &heldMemory, &heldPods, &heldLabs)
	if readError(w, err) {
		return
	}
	w.Header().Set("Content-Type", "text/plain; version=0.0.4")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = fmt.Fprintf(w, `# TYPE shawnlab_environment_active gauge
shawnlab_environment_active %d
# TYPE shawnlab_environment_pending_jobs gauge
shawnlab_environment_pending_jobs %d
# TYPE shawnlab_environment_outbox_pending gauge
shawnlab_environment_outbox_pending %d
# TYPE shawnlab_environment_oldest_pending_stage_seconds gauge
shawnlab_environment_oldest_pending_stage_seconds %f
# TYPE shawnlab_environment_reserved_cpu_millicores gauge
shawnlab_environment_reserved_cpu_millicores %d
# TYPE shawnlab_environment_reserved_memory_mib gauge
shawnlab_environment_reserved_memory_mib %d
# TYPE shawnlab_environment_reserved_pods gauge
shawnlab_environment_reserved_pods %d
# TYPE shawnlab_environment_reserved_labs gauge
shawnlab_environment_reserved_labs %d
`, active, pending, outbox, oldest, heldCPU, heldMemory, heldPods, heldLabs)
}

func authorize(next http.HandlerFunc, tokens ...string) http.HandlerFunc {
	keys := make([][sha256.Size]byte, len(tokens))
	for i, token := range tokens {
		keys[i] = sha256.Sum256([]byte(token))
	}
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		hash := sha256.Sum256([]byte(token))
		valid := 0
		for _, key := range keys {
			valid |= subtle.ConstantTimeCompare(hash[:], key[:])
		}
		if !ok || valid != 1 {
			problem(w, http.StatusUnauthorized, "UNAUTHENTICATED")
			return
		}
		next(w, r)
	}
}

func (s store) snapshotHTTP(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("environmentId")
	if !identifier.MatchString(id) {
		problem(w, http.StatusBadRequest, "INVALID_ENVIRONMENT_ID")
		return
	}
	e, err := s.readSnapshot(r.Context(), id)
	if !readError(w, err) {
		jsonResponse(w, http.StatusOK, e)
	}
}

func (s store) terminalHTTP(w http.ResponseWriter, r *http.Request) {
	id, node := r.PathValue("environmentId"), r.PathValue("node")
	if !identifier.MatchString(id) || !nodeName.MatchString(node) {
		problem(w, http.StatusBadRequest, "INVALID_TARGET")
		return
	}
	generation, err := strconv.ParseInt(r.URL.Query().Get("generation"), 10, 64)
	if err != nil || generation < 1 {
		problem(w, http.StatusBadRequest, "INVALID_GENERATION")
		return
	}
	e, err := s.lookupTerminal(r.Context(), id, node)
	if readError(w, err) {
		return
	}
	switch {
	case e.Expired:
		problem(w, http.StatusGone, "ENVIRONMENT_EXPIRED")
	case e.Status == terminating || e.Status == terminated:
		problem(w, http.StatusGone, "ENVIRONMENT_TERMINATED")
	case generation != e.Generation:
		problem(w, http.StatusConflict, "GENERATION_MISMATCH")
	case e.Status != ready || e.ExpiresAt == nil:
		problem(w, http.StatusConflict, "ENVIRONMENT_NOT_READY")
	case e.Node == nil:
		problem(w, http.StatusNotFound, "NODE_NOT_FOUND")
	case !e.Node.Enabled:
		problem(w, http.StatusForbidden, "TERMINAL_DISABLED")
	default:
		jsonResponse(w, http.StatusOK, struct {
			snapshot
			Enabled bool   `json:"terminalEnabled"`
			Target  target `json:"target"`
		}{e.snapshot, true, e.Node.Target})
	}
}

func readError(w http.ResponseWriter, err error) bool {
	if errors.Is(err, pgx.ErrNoRows) {
		problem(w, http.StatusNotFound, "ENVIRONMENT_NOT_FOUND")
	} else if err != nil {
		slog.Error("environment read failed", "error", err)
		problem(w, http.StatusServiceUnavailable, "DATABASE_UNAVAILABLE")
	}
	return err != nil
}

func problem(w http.ResponseWriter, status int, code string) {
	jsonResponse(w, status, map[string]string{"code": code})
}

func jsonResponse(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	if err := json.NewEncoder(w).Encode(value); err != nil && !errors.Is(err, io.EOF) {
		slog.Debug("write HTTP response failed", "error", err)
	}
}
