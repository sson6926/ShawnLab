//go:build linux

package main

import (
	"io"
	"os"
	"syscall"
	"unicode/utf8"
)

const maxFile = 4096

func main() {
	if len(os.Args) != 3 {
		os.Exit(43)
	}
	os.Exit(read(os.Args[1], os.Args[2], os.Stdout))
}

func read(workspace, relative string, output io.Writer) int {
	root, err := os.OpenRoot(workspace)
	if err != nil {
		return 43
	}
	defer root.Close()
	file, err := root.OpenFile(relative, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		// Includes missing files and paths that would escape the workspace.
		return 42
	}
	defer file.Close()
	stat, err := file.Stat()
	if err != nil {
		return 43
	}
	if !stat.Mode().IsRegular() || stat.Size() > maxFile {
		return 42
	}
	content, err := io.ReadAll(io.LimitReader(file, maxFile+1))
	if err != nil {
		return 43
	}
	if len(content) > maxFile || !utf8.Valid(content) {
		return 42
	}
	if _, err := output.Write(content); err != nil {
		return 43
	}
	return 0
}
