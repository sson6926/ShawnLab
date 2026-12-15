package main

import (
	"fmt"
	"os"
	"testing"
	"time"

	auth "k8s.io/api/authorization/v1"
	core "k8s.io/api/core/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/rest"
	"k8s.io/client-go/tools/clientcmd"
)

func TestK3sLifecycleAndScope(t *testing.T) {
	path := os.Getenv("TEST_KUBECONFIG")
	if path == "" {
		t.Skip("TEST_KUBECONFIG must point to a disposable K3s cluster with k8s/access.yaml")
	}
	ctx, s := testStore(t)
	config, err := clientcmd.BuildConfigFromFlags("", path)
	requireOK(t, err)
	config.Timeout = 5 * time.Second
	config.Impersonate = rest.ImpersonationConfig{
		UserName: "system:serviceaccount:shawnlab-system:environment-service",
	}
	api, err := kubernetes.NewForConfig(config)
	requireOK(t, err)
	k := cluster{api: api, gatewayNamespace: "shawnlab-system", gatewayAccount: "terminal-gateway"}
	r := reconciler{store: s, cluster: k}

	_, err = api.CoreV1().Pods("default").Create(ctx, &core.Pod{
		ObjectMeta: meta.ObjectMeta{Name: "scope-check"},
		Spec:       core.PodSpec{Containers: []core.Container{{Name: "main", Image: "busybox:1.37"}}},
	}, meta.CreateOptions{DryRun: []string{meta.DryRunAll}})
	if !apierrors.IsInvalid(err) && !apierrors.IsForbidden(err) {
		t.Fatalf("pod creation outside lab scope should be denied, got %v", err)
	}
	err = api.CoreV1().Namespaces().Delete(ctx, "shawnlab-system", meta.DeleteOptions{DryRun: []string{meta.DryRunAll}})
	if !apierrors.IsInvalid(err) && !apierrors.IsForbidden(err) {
		t.Fatalf("namespace deletion outside lab scope should be denied, got %v", err)
	}
	id := fmt.Sprintf("k3s-%d", time.Now().UnixNano())
	requireOK(t, applyTest(t, ctx, s, "k3s-provision", id, provisionCommand, testSpec))
	waitFor := func(status string, generation int64) {
		t.Helper()
		for ctx.Err() == nil {
			runJob(t, ctx, r, id)
			e, err := s.readSnapshot(ctx, id)
			requireOK(t, err)
			if e.Status == status && e.Generation == generation {
				return
			}
			if status == ready && (e.Status == failed || e.Status == terminating || e.Status == terminated) {
				t.Fatalf("K3s provisioning failed: %+v", e)
			}
			time.Sleep(200 * time.Millisecond)
		}
		t.Fatalf("K3s reconcile did not reach %s at generation %d", status, generation)
	}
	waitFor(ready, 1)

	gatewayConfig := rest.CopyConfig(config)
	gatewayConfig.Impersonate.UserName = "system:serviceaccount:shawnlab-system:terminal-gateway"
	gateway, err := kubernetes.NewForConfig(gatewayConfig)
	requireOK(t, err)
	for namespace, want := range map[string]bool{namespaceFor(id, 1): true, "default": false} {
		review, err := gateway.AuthorizationV1().SelfSubjectAccessReviews().Create(ctx, &auth.SelfSubjectAccessReview{
			Spec: auth.SelfSubjectAccessReviewSpec{ResourceAttributes: &auth.ResourceAttributes{
				Namespace: namespace, Verb: "create", Resource: "pods", Subresource: "exec",
			}},
		}, meta.CreateOptions{})
		requireOK(t, err)
		if review.Status.Allowed != want {
			t.Fatalf("Gateway exec permission in %s = %v, want %v", namespace, review.Status.Allowed, want)
		}
	}
	requireOK(t, applyTest(t, ctx, s, "k3s-reset", id, resetCommand, `{"expectedGeneration":1}`))
	waitFor(ready, 2)
	requireOK(t, applyTest(t, ctx, s, "k3s-terminate", id, terminateCommand, `{}`))
	waitFor(terminated, 2)
}
