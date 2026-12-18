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
	"regexp"
	"strings"
	"time"

	core "k8s.io/api/core/v1"
	"k8s.io/client-go/tools/remotecommand"
)

var checkerWorkspace = regexp.MustCompile(`^/[a-zA-Z0-9_-]+(?:/[a-zA-Z0-9_-]+)*$`)
var checkerNode = regexp.MustCompile(`^[a-z0-9]([-a-z0-9]{0,30}[a-z0-9])?$`)

type textFileRequest struct {
	Session      string `json:"sessionId"`
	Environment  string `json:"environmentId"`
	Generation   int64  `json:"generation"`
	Node         string `json:"node"`
	Workspace    string `json:"workspace"`
	RelativePath string `json:"relativePath"`
	ExpectedText string `json:"expectedText"`
}

func fileTextEqualsHandler(token string, resolver authority,
	check func(context.Context, target, textFileRequest) (bool, error)) http.HandlerFunc {
	key := sha256.Sum256([]byte("Bearer " + token))
	return func(w http.ResponseWriter, r *http.Request) {
		auth := sha256.Sum256([]byte(r.Header.Get("Authorization")))
		if subtle.ConstantTimeCompare(auth[:], key[:]) != 1 {
			http.Error(w, "Unauthorized", http.StatusUnauthorized)
			return
		}
		var request textFileRequest
		decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 32*1024))
		decoder.DisallowUnknownFields()
		if err := decoder.Decode(&request); err != nil || decoder.Decode(new(any)) != io.EOF || !request.valid() {
			http.Error(w, "Invalid validation request", http.StatusBadRequest)
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 3*time.Second)
		defer cancel()
		grant := grant{Session: request.Session, Environment: request.Environment, Generation: request.Generation, Node: request.Node}
		initial, err := resolver.resolve(ctx, grant)
		if err != nil {
			http.Error(w, "Environment unavailable", http.StatusConflict)
			return
		}
		passed, err := check(ctx, initial.Target, request)
		if err != nil {
			http.Error(w, "Could not check answer file", http.StatusServiceUnavailable)
			return
		}
		current, err := resolver.resolve(ctx, grant)
		if err != nil || current.Target.UID != initial.Target.UID {
			http.Error(w, "Environment changed", http.StatusConflict)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(map[string]bool{"passed": passed})
	}
}

func (r textFileRequest) valid() bool {
	if !idPattern.MatchString(r.Session) || !idPattern.MatchString(r.Environment) || r.Generation < 1 ||
		!checkerNode.MatchString(r.Node) || !checkerWorkspace.MatchString(r.Workspace) ||
		len([]rune(r.RelativePath)) > 240 || len(r.ExpectedText) > 4096 || strings.ContainsRune(r.RelativePath, '\\') {
		return false
	}
	for _, char := range r.RelativePath {
		if char < 32 || char == 127 {
			return false
		}
	}
	for _, part := range strings.Split(r.RelativePath, "/") {
		if part == "" || part == "." || part == ".." {
			return false
		}
	}
	return true
}

func (k kubeExecutor) checkTextFile(ctx context.Context, t target, request textFileRequest) (bool, error) {
	command := []string{"/usr/local/bin/shawnlab-read-answer", request.Workspace, request.RelativePath}
	exec, err := k.connect(ctx, t, &core.PodExecOptions{Container: t.Container, Command: command, Stdout: true})
	if err != nil {
		return false, err
	}
	var output textFileOutput
	if err := exec.StreamWithContext(ctx, remotecommand.StreamOptions{Stdout: &output}); err != nil {
		var exit interface{ ExitStatus() int }
		if errors.As(err, &exit) && exit.ExitStatus() == 42 {
			return false, nil
		}
		return false, err
	}
	return bytes.Equal(bytes.TrimSuffix(output.Bytes(), []byte("\n")), []byte(request.ExpectedText)), nil
}

type textFileOutput struct{ bytes.Buffer }

func (b *textFileOutput) Write(p []byte) (int, error) {
	if len(p) > 4096-b.Len() {
		return 0, errors.New("answer output too large")
	}
	return b.Buffer.Write(p)
}
