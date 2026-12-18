package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	core "k8s.io/api/core/v1"
	"k8s.io/client-go/tools/remotecommand"
)

func answerFileHandler(token string, resolver authority, check func(context.Context, target) (bool, error)) http.HandlerFunc {
	key := sha256.Sum256([]byte("Bearer " + token))
	return func(w http.ResponseWriter, r *http.Request) {
		auth := sha256.Sum256([]byte(r.Header.Get("Authorization")))
		if subtle.ConstantTimeCompare(key[:], auth[:]) != 1 {
			http.Error(w, "Unauthorized", http.StatusUnauthorized)
			return
		}
		var request struct {
			Session     string `json:"sessionId"`
			Environment string `json:"environmentId"`
			Generation  int64  `json:"generation"`
		}
		decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&request); err != nil || decoder.Decode(new(any)) != io.EOF ||
			!idPattern.MatchString(request.Session) || !idPattern.MatchString(request.Environment) || request.Generation < 1 {
			http.Error(w, "Invalid validation request", http.StatusBadRequest)
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 8*time.Second)
		defer cancel()
		g := grant{Session: request.Session, Environment: request.Environment, Generation: request.Generation, Node: "workstation"}
		initial, err := resolver.resolve(ctx, g)
		if err != nil {
			http.Error(w, "Environment unavailable", http.StatusConflict)
			return
		}
		passed, err := check(ctx, initial.Target)
		if err != nil {
			http.Error(w, "Could not check answer file", http.StatusServiceUnavailable)
			return
		}
		current, err := resolver.resolve(ctx, g)
		if err != nil || current.Target.UID != initial.Target.UID {
			http.Error(w, "Environment changed", http.StatusConflict)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(map[string]bool{"passed": passed})
	}
}

func (k kubeExecutor) checkAnswerFile(ctx context.Context, t target) (bool, error) {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	// This command is fixed and reads at most 129 bytes. No request values are interpolated.
	command := []string{"/bin/sh", "-c",
		"test -f /tmp/shawnlab-answer.txt || exit 42; exec /bin/busybox head -c 129 /tmp/shawnlab-answer.txt"}
	exec, err := k.connect(ctx, t, &core.PodExecOptions{Container: t.Container, Command: command, Stdout: true})
	if err != nil {
		return false, err
	}
	var output answerOutput
	if err := exec.StreamWithContext(ctx, remotecommand.StreamOptions{Stdout: &output}); err != nil {
		var exit interface{ ExitStatus() int }
		if errors.As(err, &exit) && exit.ExitStatus() == 42 {
			return false, nil
		}
		return false, err
	}
	return bytes.Equal(bytes.TrimSuffix(output.Bytes(), []byte("\n")), []byte("hello-shawnlab")), nil
}

type answerOutput struct{ bytes.Buffer }

func (b *answerOutput) Write(p []byte) (int, error) {
	if len(p) > 129-b.Len() {
		return 0, errors.New("answer output too large")
	}
	return b.Buffer.Write(p)
}
