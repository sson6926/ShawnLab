package main

import (
	"context"
	"errors"
	"io"
	"net/http"
	"sync"

	core "k8s.io/api/core/v1"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/util/httpstream"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/kubernetes/scheme"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/remotecommand"
)

type terminalExecutor interface {
	stream(context.Context, target, io.Reader, io.Writer, *sizes) error
}

type kubeExecutor struct {
	config *rest.Config
	client kubernetes.Interface
}

func (k kubeExecutor) stream(ctx context.Context, t target, in io.Reader, out io.Writer, size *sizes) error {
	params := &core.PodExecOptions{Container: t.Container, Command: t.Shell, Stdin: true, Stdout: true, TTY: true}
	exec, err := k.connect(ctx, t, params)
	if err != nil {
		return err
	}
	if err = exec.StreamWithContext(ctx, remotecommand.StreamOptions{
		Stdin: in, Stdout: out, Tty: true, TerminalSizeQueue: size,
	}); err != nil {
		var exit interface{ ExitStatus() int }
		if !errors.As(err, &exit) {
			return errors.New("EXEC_FAILED")
		}
	}
	return nil
}

func (k kubeExecutor) connect(ctx context.Context, t target, params *core.PodExecOptions) (remotecommand.Executor, error) {
	pods := k.client.CoreV1()
	pod, err := pods.Pods(t.Namespace).Get(ctx, t.Pod, meta.GetOptions{})
	if err != nil || string(pod.UID) != t.UID || pod.DeletionTimestamp != nil || !podReady(pod, t.Container) {
		return nil, errors.New("TARGET_UNAVAILABLE")
	}
	url := pods.RESTClient().Post().Namespace(t.Namespace).Resource("pods").Name(t.Pod).
		SubResource("exec").VersionedParams(params, scheme.ParameterCodec).URL()
	ws, err := remotecommand.NewWebSocketExecutor(k.config, http.MethodGet, url.String())
	if err != nil {
		return nil, errors.New("EXEC_FAILED")
	}
	spdy, err := remotecommand.NewSPDYExecutor(k.config, http.MethodPost, url)
	if err != nil {
		return nil, errors.New("EXEC_FAILED")
	}
	exec, err := remotecommand.NewFallbackExecutor(ws, spdy, func(err error) bool {
		return ctx.Err() == nil && httpstream.IsUpgradeFailure(err)
	})
	if err != nil {
		return nil, errors.New("EXEC_FAILED")
	}
	return exec, nil
}

func podReady(pod *core.Pod, container string) bool {
	if pod.Status.Phase != core.PodRunning {
		return false
	}
	ready := false
	for _, condition := range pod.Status.Conditions {
		ready = ready || (condition.Type == core.PodReady && condition.Status == core.ConditionTrue)
	}
	for _, status := range pod.Status.ContainerStatuses {
		if status.Name == container {
			return ready && status.Ready && status.State.Running != nil
		}
	}
	return false
}

type sizes struct {
	ctx     context.Context
	ready   chan struct{}
	once    sync.Once
	pending chan remotecommand.TerminalSize
}

func newSizes(ctx context.Context, initial control) *sizes {
	q := &sizes{ctx: ctx, ready: make(chan struct{}), pending: make(chan remotecommand.TerminalSize, 1)}
	q.set(initial.Cols, initial.Rows)
	return q
}

func (q *sizes) Next() *remotecommand.TerminalSize {
	// client-go v0.34 starts consuming the queue after creating the TTY streams.
	q.once.Do(func() { close(q.ready) })
	select {
	case size := <-q.pending:
		return &size
	case <-q.ctx.Done():
		return nil
	}
}

func (q *sizes) set(cols, rows uint16) {
	select {
	case <-q.pending:
	default:
	}
	q.pending <- remotecommand.TerminalSize{Width: cols, Height: rows}
}
