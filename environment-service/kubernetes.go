package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"reflect"

	core "k8s.io/api/core/v1"
	netapi "k8s.io/api/networking/v1"
	rbac "k8s.io/api/rbac/v1"
	apierrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/resource"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/kubernetes"
)

const (
	managedLabel = "shawnlab.io/managed"
	ownerKey     = "shawnlab.io/environment"
	specKey      = "shawnlab.io/spec-hash"
	terminalRole = "shawnlab-lab-terminal"
)

var errTargetUnavailable = errors.New("lab target unavailable")

type cluster struct {
	api              kubernetes.Interface
	gatewayNamespace string
	gatewayAccount   string
}

func owned(e environment, object meta.Object) bool {
	return object.GetLabels()[managedLabel] == "true" &&
		object.GetAnnotations()[ownerKey] == e.ID
}

func objectMeta(e environment, name string) meta.ObjectMeta {
	return meta.ObjectMeta{
		Name: name, Labels: map[string]string{managedLabel: "true"},
		Annotations: map[string]string{ownerKey: e.ID},
	}
}

func (k cluster) ensureNamespace(ctx context.Context, e environment) (*core.Namespace, error) {
	namespaces := k.api.CoreV1().Namespaces()
	ns, err := namespaces.Get(ctx, e.Namespace, meta.GetOptions{})
	if apierrors.IsNotFound(err) && e.UID != "" {
		return nil, errTargetUnavailable
	}
	if apierrors.IsNotFound(err) {
		m := objectMeta(e, e.Namespace)
		m.Labels["pod-security.kubernetes.io/enforce"] = "restricted"
		ns, err = namespaces.Create(ctx, &core.Namespace{ObjectMeta: m}, meta.CreateOptions{})
		if apierrors.IsAlreadyExists(err) {
			ns, err = namespaces.Get(ctx, e.Namespace, meta.GetOptions{})
		}
	}
	if err != nil {
		return nil, err
	}
	if !owned(e, ns) || (e.UID != "" && e.UID != string(ns.UID)) ||
		ns.DeletionTimestamp != nil || ns.Labels["pod-security.kubernetes.io/enforce"] != "restricted" {
		return nil, fmt.Errorf("%w: unexpected namespace identity or policy", errTargetUnavailable)
	}
	return ns, nil
}

func (k cluster) provision(ctx context.Context, e environment) (map[string]resolvedNode, error) {
	if _, err := k.ensureNamespace(ctx, e); err != nil {
		return nil, err
	}
	if err := k.ensureIsolation(ctx, e); err != nil {
		return nil, err
	}
	nodes := make(map[string]resolvedNode, len(e.Spec.Nodes))
	allReady := true
	for _, n := range e.Spec.Nodes {
		pod, err := k.ensurePod(ctx, e, n)
		if err != nil {
			return nil, err
		}
		if pod.DeletionTimestamp != nil || pod.Status.Phase == core.PodFailed || pod.Status.Phase == core.PodSucceeded {
			return nil, fmt.Errorf("%w: pod %s stopped during provisioning", errTargetUnavailable, pod.Name)
		}
		if !podReady(pod) {
			allReady = false
		}
		nodes[n.Name] = resolvedNode{Enabled: n.TerminalEnabled, Target: target{
			Namespace: e.Namespace, PodName: pod.Name, PodUID: string(pod.UID),
			ContainerName: "main", Shell: n.Shell,
		}}
	}
	if !allReady {
		return nil, nil
	}
	return nodes, nil
}

func quantities(cpu, memory int64) core.ResourceList {
	return core.ResourceList{
		core.ResourceCPU:    *resource.NewMilliQuantity(cpu, resource.DecimalSI),
		core.ResourceMemory: *resource.NewQuantity(memory*1024*1024, resource.BinarySI),
	}
}

func (k cluster) ensureIsolation(ctx context.Context, e environment) error {
	b := e.Spec.resources()
	hard := core.ResourceList{core.ResourcePods: *resource.NewQuantity(b.Pods, resource.DecimalSI)}
	for name, amount := range quantities(b.CPU, b.Memory) {
		hard[core.ResourceName("requests."+string(name))] = amount
		hard[core.ResourceName("limits."+string(name))] = amount
	}
	quotas := k.api.CoreV1().ResourceQuotas(e.Namespace)
	q := &core.ResourceQuota{ObjectMeta: objectMeta(e, "lab"), Spec: core.ResourceQuotaSpec{Hard: hard}}
	foundQuota, err := quotas.Get(ctx, q.Name, meta.GetOptions{})
	if apierrors.IsNotFound(err) {
		foundQuota, err = quotas.Create(ctx, q, meta.CreateOptions{})
	}
	if err != nil {
		return err
	}
	if !owned(e, foundQuota) || !sameResources(hard, foundQuota.Spec.Hard) || len(foundQuota.Spec.Scopes) != 0 ||
		foundQuota.Spec.ScopeSelector != nil {
		return fmt.Errorf("%w: unexpected resource quota", errTargetUnavailable)
	}
	policies := k.api.NetworkingV1().NetworkPolicies(e.Namespace)
	policy := &netapi.NetworkPolicy{
		ObjectMeta: objectMeta(e, "lab-isolation"),
		Spec: netapi.NetworkPolicySpec{
			PodSelector: meta.LabelSelector{},
			PolicyTypes: []netapi.PolicyType{netapi.PolicyTypeIngress, netapi.PolicyTypeEgress},
		},
	}
	foundPolicy, err := policies.Get(ctx, policy.Name, meta.GetOptions{})
	if apierrors.IsNotFound(err) {
		foundPolicy, err = policies.Create(ctx, policy, meta.CreateOptions{})
	}
	if err != nil {
		return err
	}
	if !owned(e, foundPolicy) || !reflect.DeepEqual(policy.Spec, foundPolicy.Spec) {
		return fmt.Errorf("%w: unexpected network policy", errTargetUnavailable)
	}
	for _, n := range e.Spec.Nodes {
		if n.TerminalEnabled {
			return k.ensureTerminalBinding(ctx, e)
		}
	}
	return nil
}

func (k cluster) ensureTerminalBinding(ctx context.Context, e environment) error {
	bindings := k.api.RbacV1().RoleBindings(e.Namespace)
	want := &rbac.RoleBinding{
		ObjectMeta: objectMeta(e, "terminal-gateway"),
		RoleRef:    rbac.RoleRef{APIGroup: rbac.GroupName, Kind: "ClusterRole", Name: terminalRole},
		Subjects:   []rbac.Subject{{Kind: "ServiceAccount", Name: k.gatewayAccount, Namespace: k.gatewayNamespace}},
	}
	binding, err := bindings.Get(ctx, want.Name, meta.GetOptions{})
	if apierrors.IsNotFound(err) {
		binding, err = bindings.Create(ctx, want, meta.CreateOptions{})
	}
	if err != nil {
		return err
	}
	if !owned(e, binding) || binding.RoleRef != want.RoleRef || !reflect.DeepEqual(binding.Subjects, want.Subjects) {
		return fmt.Errorf("%w: unexpected terminal role binding", errTargetUnavailable)
	}
	return nil
}

func (k cluster) ensurePod(ctx context.Context, e environment, n nodeSpec) (*core.Pod, error) {
	pods := k.api.CoreV1().Pods(e.Namespace)
	raw, err := json.Marshal(n)
	if err != nil {
		return nil, err
	}
	hash := sha256.Sum256(raw)
	m := objectMeta(e, n.Name)
	m.Annotations[specKey] = fmt.Sprintf("%x", hash)
	runAs := int64(1000)
	asNonRoot, disabled := true, false
	resources := quantities(n.CPUMillicores, n.MemoryMiB)
	want := &core.Pod{
		ObjectMeta: m,
		Spec: core.PodSpec{
			AutomountServiceAccountToken: &disabled,
			EnableServiceLinks:           &disabled,
			RestartPolicy:                core.RestartPolicyNever,
			SecurityContext: &core.PodSecurityContext{
				RunAsNonRoot: &asNonRoot,
				RunAsUser:    &runAs,
				RunAsGroup:   &runAs,
				SeccompProfile: &core.SeccompProfile{
					Type: core.SeccompProfileTypeRuntimeDefault,
				},
			},
			Containers: []core.Container{{
				Name: "main", Image: n.Image, Command: n.Command, ImagePullPolicy: core.PullIfNotPresent,
				Resources: core.ResourceRequirements{Requests: resources, Limits: resources},
				SecurityContext: &core.SecurityContext{
					AllowPrivilegeEscalation: &disabled,
					Capabilities:             &core.Capabilities{Drop: []core.Capability{"ALL"}},
				},
			}},
		},
	}
	pod, err := pods.Get(ctx, want.Name, meta.GetOptions{})
	if apierrors.IsNotFound(err) {
		pod, err = pods.Create(ctx, want, meta.CreateOptions{})
	}
	if err != nil {
		return nil, err
	}
	if !owned(e, pod) || pod.Annotations[specKey] != m.Annotations[specKey] || len(pod.Spec.Containers) != 1 {
		return nil, fmt.Errorf("%w: unexpected pod identity or configuration", errTargetUnavailable)
	}
	got := pod.Spec.Containers[0]
	if got.Name != "main" || got.Image != n.Image || !reflect.DeepEqual(got.Command, n.Command) ||
		!sameResources(got.Resources.Requests, resources) || !sameResources(got.Resources.Limits, resources) {
		return nil, fmt.Errorf("%w: unexpected pod container configuration", errTargetUnavailable)
	}
	return pod, nil
}

func sameResources(want, got core.ResourceList) bool {
	if len(want) != len(got) {
		return false
	}
	for key, amount := range want {
		other, ok := got[key]
		if !ok || !amount.Equal(other) {
			return false
		}
	}
	return true
}

func podReady(pod *core.Pod) bool {
	if pod.Status.Phase == core.PodRunning {
		for _, c := range pod.Status.Conditions {
			if c.Type == core.PodReady {
				return c.Status == core.ConditionTrue
			}
		}
	}
	return false
}

func (k cluster) checkTargets(ctx context.Context, e environment, targets []target) error {
	if _, err := k.ensureNamespace(ctx, e); err != nil {
		return err
	}
	if len(targets) != len(e.Spec.Nodes) {
		return fmt.Errorf("%w: missing saved targets", errTargetUnavailable)
	}
	pods := k.api.CoreV1().Pods(e.Namespace)
	for _, t := range targets {
		pod, err := pods.Get(ctx, t.PodName, meta.GetOptions{})
		if apierrors.IsNotFound(err) {
			return errTargetUnavailable
		}
		if err != nil {
			return err
		}
		if !owned(e, pod) || string(pod.UID) != t.PodUID || pod.DeletionTimestamp != nil ||
			pod.Status.Phase == core.PodFailed || pod.Status.Phase == core.PodSucceeded {
			return errTargetUnavailable
		}
	}
	return nil
}

func (k cluster) cleanup(ctx context.Context, e environment) (bool, error) {
	namespaces := k.api.CoreV1().Namespaces()
	ns, err := namespaces.Get(ctx, e.Namespace, meta.GetOptions{})
	if apierrors.IsNotFound(err) {
		return true, nil
	}
	if err != nil {
		return false, err
	}
	if !owned(e, ns) || (e.UID != "" && types.UID(e.UID) != ns.UID) {
		return false, errors.New("namespace ownership mismatch during cleanup")
	}
	if ns.DeletionTimestamp != nil {
		return false, nil
	}
	err = namespaces.Delete(ctx, ns.Name, meta.DeleteOptions{Preconditions: &meta.Preconditions{UID: &ns.UID}})
	if apierrors.IsNotFound(err) {
		return true, nil
	}
	return false, err
}
