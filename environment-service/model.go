package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"strings"
	"time"
)

const (
	requested    = "REQUESTED"
	provisioning = "PROVISIONING"
	ready        = "READY"
	resetting    = "RESETTING"
	failed       = "FAILED"
	terminating  = "TERMINATING"
	terminated   = "TERMINATED"

	provisionCommand = "environment.provision.requested"
	resetCommand     = "environment.reset.requested"
	terminateCommand = "environment.terminate.requested"
)

var (
	identifier = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}$`)
	nodeName   = regexp.MustCompile(`^[a-z0-9]([-a-z0-9]{0,30}[a-z0-9])?$`)
)

type budget struct {
	CPU    int64
	Memory int64
	Pods   int64
	Labs   int64
}

type nodeSpec struct {
	Name            string   `json:"name"`
	Image           string   `json:"image"`
	CPUMillicores   int64    `json:"cpuMillicores"`
	MemoryMiB       int64    `json:"memoryMiB"`
	TerminalEnabled bool     `json:"terminalEnabled"`
	Command         []string `json:"command,omitempty"`
	Shell           []string `json:"shell,omitempty"`
}

type labSpec struct {
	Nodes []nodeSpec `json:"nodes"`
}

func (s labSpec) resources() budget {
	b := budget{Labs: 1, Pods: int64(len(s.Nodes))}
	for _, n := range s.Nodes {
		b.CPU += n.CPUMillicores
		b.Memory += n.MemoryMiB
	}
	return b
}

type provisionPayload struct {
	LabVersionID string  `json:"labVersionId"`
	Spec         labSpec `json:"spec"`
	TTLSeconds   int     `json:"ttlSeconds"`
}

type resetPayload struct {
	Generation int64 `json:"expectedGeneration"`
}

type terminatePayload struct {
	Reason string `json:"reason"`
}

type command struct {
	ID            string          `json:"commandId"`
	Type          string          `json:"type"`
	Version       int             `json:"schemaVersion"`
	EnvironmentID string          `json:"environmentId"`
	SessionID     string          `json:"sessionId"`
	Payload       json.RawMessage `json:"payload"`
}

func decodeJSON(raw []byte, dst any) error {
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(dst); err != nil {
		return err
	}
	if err := dec.Decode(new(any)); err != io.EOF {
		return errors.New("expected exactly one JSON value")
	}
	return nil
}

func parseCommand(raw []byte, routingKey string) (command, []byte, error) {
	var c command
	if len(raw) > 128*1024 {
		return c, nil, errors.New("command exceeds size limit")
	}
	if err := decodeJSON(raw, &c); err != nil {
		return c, nil, err
	}
	if c.Version != 1 || c.Type != routingKey || !identifier.MatchString(c.ID) ||
		!identifier.MatchString(c.EnvironmentID) || !identifier.MatchString(c.SessionID) {
		return c, nil, errors.New("invalid command envelope")
	}
	if len(c.Payload) == 0 || c.Payload[0] != '{' {
		return c, nil, errors.New("expected an object payload")
	}
	var payload any
	switch c.Type {
	case provisionCommand:
		var p provisionPayload
		if err := decodeJSON(c.Payload, &p); err != nil {
			return c, nil, err
		}
		if !identifier.MatchString(p.LabVersionID) || p.TTLSeconds < 1 || p.TTLSeconds > 86400 {
			return c, nil, errors.New("invalid labVersionId or ttlSeconds")
		}
		if err := p.Spec.validate(); err != nil {
			return c, nil, err
		}
		payload = p
	case resetCommand:
		var p resetPayload
		if err := decodeJSON(c.Payload, &p); err != nil {
			return c, nil, err
		}
		if p.Generation < 1 {
			return c, nil, errors.New("invalid expectedGeneration")
		}
		payload = p
	case terminateCommand:
		var p terminatePayload
		if err := decodeJSON(c.Payload, &p); err != nil {
			return c, nil, err
		}
		if p.Reason == "" {
			p.Reason = "USER_REQUESTED_TERMINATION"
		}
		if !identifier.MatchString(p.Reason) {
			return c, nil, errors.New("invalid termination reason")
		}
		payload = p
	default:
		return c, nil, errors.New("unknown command type")
	}
	c.Payload, _ = json.Marshal(payload)
	canonical, _ := json.Marshal(c)
	hash := sha256.Sum256(canonical)
	return c, hash[:], nil
}

func (s labSpec) validate() error {
	if len(s.Nodes) < 1 || len(s.Nodes) > 32 {
		return errors.New("expected 1 to 32 nodes")
	}
	names := make(map[string]bool, len(s.Nodes))
	for _, n := range s.Nodes {
		if !nodeName.MatchString(n.Name) || names[n.Name] {
			return fmt.Errorf("invalid or duplicate node %q", n.Name)
		}
		names[n.Name] = true
		if n.Image == "" || len(n.Image) > 512 || strings.ContainsAny(n.Image, " \t\r\n") ||
			n.CPUMillicores < 1 || n.CPUMillicores > 64000 || n.MemoryMiB < 16 || n.MemoryMiB > 131072 {
			return fmt.Errorf("invalid image or resources for node %q", n.Name)
		}
		if n.TerminalEnabled && (len(n.Shell) == 0 || !strings.HasPrefix(n.Shell[0], "/")) {
			return fmt.Errorf("terminal node %q requires an absolute shell executable", n.Name)
		}
		for _, args := range [][]string{n.Command, n.Shell} {
			if len(args) > 32 {
				return fmt.Errorf("too many arguments for node %q", n.Name)
			}
			for _, arg := range args {
				if len(arg) > 2048 || strings.ContainsRune(arg, 0) {
					return fmt.Errorf("invalid argument for node %q", n.Name)
				}
			}
		}
	}
	return nil
}

type snapshot struct {
	ID         string     `json:"environmentId"`
	SessionID  string     `json:"sessionId"`
	Generation int64      `json:"generation"`
	Revision   int64      `json:"revision"`
	Status     string     `json:"status"`
	ExpiresAt  *time.Time `json:"expiresAt"`
}

type environment struct {
	snapshot
	Spec      labSpec
	Deadline  *time.Time
	Namespace string
	UID       string
	Reason    string
}

type target struct {
	Namespace     string   `json:"namespace"`
	PodName       string   `json:"podName"`
	PodUID        string   `json:"podUid"`
	ContainerName string   `json:"containerName"`
	Shell         []string `json:"shell"`
}

type resolvedNode struct {
	Enabled bool
	Target  target
}

func namespaceFor(id string, generation int64) string {
	hash := sha256.Sum256([]byte(id))
	return fmt.Sprintf("shawnlab-%x-g%d", hash[:12], generation)
}
