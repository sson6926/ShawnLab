//go:build linux

package main

import (
	"bytes"
	"os"
	"path/filepath"
	"testing"
)

func TestReadConfinesToWorkspace(t *testing.T) {
	workspace := t.TempDir()
	outside := filepath.Join(t.TempDir(), "outside.txt")
	if err := os.WriteFile(outside, []byte("outside"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(workspace, "answer.txt"), []byte("hello\n"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(workspace, "oversized.txt"), make([]byte, maxFile+1), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(outside, filepath.Join(workspace, "outside-link")); err != nil {
		t.Fatal(err)
	}
	for _, test := range []struct {
		path string
		code int
		text string
	}{
		{"answer.txt", 0, "hello\n"},
		{"missing.txt", 42, ""},
		{"oversized.txt", 42, ""},
		{"outside-link", 42, ""},
		{".", 42, ""},
	} {
		var output bytes.Buffer
		if code := read(workspace, test.path, &output); code != test.code || output.String() != test.text {
			t.Errorf("read %s returned %d, %q", test.path, code, output.String())
		}
	}
}
