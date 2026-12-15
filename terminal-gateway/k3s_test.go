package main

import (
	"os"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"
)

func TestRealK3sPTY(t *testing.T) {
	path, namespace := os.Getenv("TEST_KUBECONFIG"), os.Getenv("TEST_LAB_NAMESPACE")
	if path == "" || namespace == "" {
		t.Skip("requires a disposable K3s cluster and an authorized workstation Pod")
	}
	config, err := clientcmd.BuildConfigFromFlags("", path)
	if err != nil {
		t.Fatal(err)
	}
	config.Impersonate = rest.ImpersonationConfig{UserName: "system:serviceaccount:shawnlab-system:terminal-gateway"}
	api, err := kubernetes.NewForConfig(config)
	if err != nil {
		t.Fatal(err)
	}
	pod, err := api.CoreV1().Pods(namespace).Get(t.Context(), "workstation", meta.GetOptions{})
	if err != nil {
		t.Fatal(err)
	}
	a := &testAuthority{target: resolved{ExpiresAt: time.Now().Add(time.Minute), Target: target{
		Namespace: namespace, Pod: pod.Name, UID: string(pod.UID), Container: "main", Shell: []string{"/bin/sh"},
	}}}
	_, address, token := fixture(t, a, kubeExecutor{config: config, client: api})
	ws := connect(t, address, token)
	requireControl(t, ws, "connected", "")
	if err := ws.WriteMessage(websocket.BinaryMessage, []byte("stty size\r")); err != nil {
		t.Fatal(err)
	}
	requireOutput(t, ws, "24 80")
	if err := ws.WriteJSON(control{Type: "resize", Cols: 100, Rows: 45}); err != nil {
		t.Fatal(err)
	}
	for range 3 {
		time.Sleep(150 * time.Millisecond)
		if err := ws.WriteMessage(websocket.BinaryMessage, []byte("stty size\r")); err != nil {
			t.Fatal(err)
		}
	}
	requireOutput(t, ws, "45 100")
}

func requireOutput(t *testing.T, ws *websocket.Conn, want string) {
	t.Helper()
	var output strings.Builder
	for output.Len() < 8192 {
		kind, data, err := ws.ReadMessage()
		if err != nil || kind != websocket.BinaryMessage {
			t.Fatalf("terminal output %q, error %v, preceding output %q", data, err, output.String())
		}
		output.Write(data)
		if strings.Contains(output.String(), want) {
			return
		}
	}
	t.Fatalf("missing %q in terminal output", want)
}
