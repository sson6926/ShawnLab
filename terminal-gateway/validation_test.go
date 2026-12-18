package main

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAnswerFileValidation(t *testing.T) {
	const token = "test-credential-for-validation-only"
	for _, test := range []struct {
		name   string
		auth   string
		change bool
		status int
	}{
		{name: "requires service credential", status: http.StatusUnauthorized},
		{name: "accepts a check in the current pod", auth: token, status: http.StatusOK},
		{name: "rejects result after pod replacement", auth: token, change: true, status: http.StatusConflict},
	} {
		t.Run(test.name, func(t *testing.T) {
			resolver := &testAuthority{target: resolved{Target: target{UID: "original"}}}
			if test.change {
				resolver.changed = &resolved{Target: target{UID: "replacement"}}
			}
			handler := answerFileHandler(token, resolver, func(_ context.Context, t target) (bool, error) {
				return t.UID == "original", nil
			})
			request := httptest.NewRequest(http.MethodPost, "/internal/v1/validation/answer-file",
				strings.NewReader(`{"sessionId":"session","environmentId":"env","generation":1}`))
			request.Header.Set("Authorization", "Bearer "+test.auth)
			response := httptest.NewRecorder()
			handler(response, request)
			if response.Code != test.status {
				t.Fatalf("status = %d, body = %q, want %d", response.Code, response.Body, test.status)
			}
			if test.status == http.StatusOK && strings.TrimSpace(response.Body.String()) != `{"passed":true}` {
				t.Fatalf("result = %q", response.Body)
			}
		})
	}
}
