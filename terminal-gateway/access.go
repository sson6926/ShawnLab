package main

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

var idPattern = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$`)
var nodePattern = regexp.MustCompile(`^[a-z0-9]([-a-z0-9]{0,30}[a-z0-9])?$`)

type grant struct {
	ID          string `json:"jti"`
	User        string `json:"sub"`
	Session     string `json:"sessionId"`
	Environment string `json:"environmentId"`
	Generation  int64  `json:"generation"`
	Node        string `json:"node"`
}

type ticketClaims struct {
	jwt.RegisteredClaims
	Session     string `json:"sessionId"`
	Environment string `json:"environmentId"`
	Generation  int64  `json:"generation"`
	Node        string `json:"node"`
}

func verifyTicket(key ed25519.PublicKey, raw string) (grant, error) {
	c := new(ticketClaims)
	_, err := jwt.ParseWithClaims(raw, c, func(*jwt.Token) (any, error) { return key, nil },
		jwt.WithValidMethods([]string{"EdDSA"}), jwt.WithIssuer("shawnlab-business"),
		jwt.WithAudience("terminal-gateway"), jwt.WithExpirationRequired(), jwt.WithIssuedAt())
	if err != nil || c.IssuedAt == nil || !c.ExpiresAt.Time.After(c.IssuedAt.Time) ||
		c.ExpiresAt.Sub(c.IssuedAt.Time) > 30*time.Second || c.Generation < 1 ||
		!idPattern.MatchString(c.ID) || !idPattern.MatchString(c.Subject) ||
		!idPattern.MatchString(c.Session) || !idPattern.MatchString(c.Environment) || !nodePattern.MatchString(c.Node) {
		return grant{}, errors.New("INVALID_TICKET")
	}
	return grant{c.ID, c.Subject, c.Session, c.Environment, c.Generation, c.Node}, nil
}

type target struct {
	Namespace string   `json:"namespace"`
	Pod       string   `json:"podName"`
	UID       string   `json:"podUid"`
	Container string   `json:"containerName"`
	Shell     []string `json:"shell"`
}

type resolved struct {
	Environment string    `json:"environmentId"`
	Session     string    `json:"sessionId"`
	Generation  int64     `json:"generation"`
	Revision    int64     `json:"revision"`
	Status      string    `json:"status"`
	ExpiresAt   time.Time `json:"expiresAt"`
	Enabled     bool      `json:"terminalEnabled"`
	Target      target    `json:"target"`
}

type authority interface {
	check(context.Context, grant, bool) error
	resolve(context.Context, grant) (resolved, error)
}

type upstream struct {
	http                           *http.Client
	backend, environment           string
	backendToken, environmentToken string
}

func (u upstream) check(ctx context.Context, g grant, consume bool) error {
	path := "/internal/v1/terminal/access"
	if consume {
		path = "/internal/v1/terminal/consume"
	}
	body, _ := json.Marshal(g)
	res, err := u.request(ctx, http.MethodPost, u.backend+path, u.backendToken, body)
	if err != nil {
		return errors.New("AUTHORITY_UNAVAILABLE")
	}
	defer res.Body.Close()
	switch res.StatusCode {
	case http.StatusNoContent:
		return nil
	case http.StatusForbidden:
		if consume {
			return errors.New("TICKET_REJECTED")
		}
		return errors.New("ACCESS_REVOKED")
	default:
		return errors.New("AUTHORITY_UNAVAILABLE")
	}
}

func (u upstream) resolve(ctx context.Context, g grant) (resolved, error) {
	var v resolved
	path := fmt.Sprintf("/internal/v1/environments/%s/nodes/%s/terminal-target?generation=%d",
		url.PathEscape(g.Environment), url.PathEscape(g.Node), g.Generation)
	res, err := u.request(ctx, http.MethodGet, u.environment+path, u.environmentToken, nil)
	if err != nil {
		return v, errors.New("ENVIRONMENT_UNAVAILABLE")
	}
	defer res.Body.Close()
	dec := json.NewDecoder(io.LimitReader(res.Body, 32*1024))
	switch res.StatusCode {
	case http.StatusOK:
		err = dec.Decode(&v)
	case http.StatusConflict, http.StatusGone:
		var problem struct{ Code string }
		_ = dec.Decode(&problem)
		switch problem.Code {
		case "ENVIRONMENT_EXPIRED", "ENVIRONMENT_TERMINATED":
			return v, errors.New(problem.Code)
		case "GENERATION_MISMATCH", "ENVIRONMENT_NOT_READY":
			return v, errors.New(problem.Code)
		}
		return v, errors.New("ENVIRONMENT_NOT_READY")
	case http.StatusNotFound, http.StatusForbidden:
		return v, errors.New("TARGET_UNAVAILABLE")
	default:
		return v, errors.New("ENVIRONMENT_UNAVAILABLE")
	}
	if err != nil || v.Environment != g.Environment || v.Session != g.Session || v.Generation != g.Generation ||
		v.Status != "READY" || v.Revision < 1 || !v.Enabled || v.Target.Namespace == "" || v.Target.UID == "" ||
		v.Target.Pod == "" || v.Target.Container == "" || len(v.Target.Shell) == 0 {
		return v, errors.New("TARGET_UNAVAILABLE")
	}
	if !time.Now().Before(v.ExpiresAt) {
		return v, errors.New("ENVIRONMENT_EXPIRED")
	}
	return v, nil
}

func (u upstream) request(ctx context.Context, method, address, token string, body []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, address, bytes.NewReader(body))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	return u.http.Do(req)
}
