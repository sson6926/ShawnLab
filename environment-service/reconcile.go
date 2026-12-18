package main

import (
	"context"
	"errors"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
)

type workload interface {
	ensureUID(context.Context, environment) (string, error)
	provision(context.Context, environment) (map[string]resolvedNode, error)
	checkTargets(context.Context, environment, []target) error
	cleanup(context.Context, environment) (bool, error)
}

func (k cluster) ensureUID(ctx context.Context, e environment) (string, error) {
	ns, err := k.ensureNamespace(ctx, e)
	if err != nil {
		return "", err
	}
	return string(ns.UID), nil
}

type reconciler struct {
	store
	cluster workload
}

func (r reconciler) run(ctx context.Context) {
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	for ctx.Err() == nil {
		stepCtx, cancel := context.WithTimeout(ctx, 45*time.Second)
		worked, err := r.reconcileOne(stepCtx)
		cancel()
		if err != nil && ctx.Err() == nil {
			slog.Error("reconcile step failed", "error", err)
		}
		if worked && err == nil {
			continue
		}
		select {
		case <-ctx.Done():
		case <-tick.C:
		}
	}
}

func (r reconciler) step(ctx context.Context) error {
	_, err := r.reconcileOne(ctx)
	return err
}

func (r reconciler) reconcileOne(ctx context.Context) (worked bool, err error) {
	// One infrastructure writer per database. Commands can still change desired state.
	err = r.withWorkerLock(ctx, 92153, func(conn *pgxpool.Conn) error {
		e, err := r.readJob(ctx, conn)
		if errors.Is(err, pgx.ErrNoRows) {
			return nil
		}
		if err != nil {
			return err
		}
		worked = true
		if e.Status == requested || e.Status == failed {
			return r.finish(ctx, conn, e, stepResult{})
		}
		var stop bool
		if err := conn.QueryRow(ctx, `SELECT
			COALESCE($1::timestamptz<=clock_timestamp(),false) OR
			($3 AND COALESCE($2::timestamptz<=clock_timestamp(),false))`,
			e.ExpiresAt, e.Deadline, e.Status == provisioning || e.Status == resetting).Scan(&stop); err != nil {
			return err
		}
		if stop && e.Status != terminating {
			return r.finish(ctx, conn, e, stepResult{})
		}

		result := stepResult{}
		switch e.Status {
		case provisioning:
			if e.UID == "" {
				result.uid, result.err = r.cluster.ensureUID(ctx, e)
			} else {
				result.nodes, result.err = r.cluster.provision(ctx, e)
			}
		case ready:
			targets, err := r.targets(ctx, conn, e)
			if err != nil {
				return err
			}
			result.err = r.cluster.checkTargets(ctx, e, targets)
		case resetting, terminating:
			result.cleaned, result.err = r.cluster.cleanup(ctx, e)
		}
		if result.err != nil {
			slog.Warn("workload operation failed", "environment", e.ID, "status", e.Status, "error", result.err)
		}
		return r.finish(ctx, conn, e, result)
	})
	return worked, err
}

type stepResult struct {
	uid     string
	nodes   map[string]resolvedNode
	cleaned bool
	err     error
}

func (r reconciler) finish(ctx context.Context, conn *pgxpool.Conn, e environment, result stepResult) error {
	return pgx.BeginFunc(ctx, conn, func(tx pgx.Tx) error {
		now, current, err := lockRevision(ctx, tx, e)
		if err != nil || !current {
			return err
		}
		if e.Status != terminating && e.ExpiresAt != nil && !now.Before(*e.ExpiresAt) {
			if err := transitionCommand(ctx, tx, e.snapshot, terminating, "environment.expired", "ENVIRONMENT_EXPIRED", ""); err != nil {
				return err
			}
			e.Status, e.Revision = terminating, e.Revision+1
			return emit(ctx, tx, e.snapshot, "environment.terminating", "ENVIRONMENT_EXPIRED", "")
		}
		deadlineReached := e.Deadline != nil && !now.Before(*e.Deadline)
		switch e.Status {
		case requested:
			if deadlineReached {
				return transitionCommand(ctx, tx, e.snapshot, failed, "environment.failed", "CAPACITY_TIMEOUT", "")
			}
			allocated, err := r.reserve(ctx, tx, e)
			if err != nil {
				return err
			}
			if !allocated {
				return postpone(ctx, tx, e.ID, time.Second, true)
			}
			return r.startProvisioning(ctx, tx, e, now)
		case provisioning:
			if deadlineReached {
				return transitionCommand(ctx, tx, e.snapshot, failed, "environment.failed", "PROVISION_TIMEOUT", "")
			}
			if errors.Is(result.err, errTargetUnavailable) {
				return transitionCommand(ctx, tx, e.snapshot, failed, "environment.failed", "TARGET_UNAVAILABLE", "")
			}
			if result.uid != "" {
				if _, err := tx.Exec(ctx, `
					UPDATE environment_generations SET namespace_uid=$3 WHERE environment_id=$1 AND generation=$2`,
					e.ID, e.Generation, result.uid); err != nil {
					return err
				}
				return schedule(ctx, tx, e.ID)
			}
			if result.nodes != nil {
				return r.markReady(ctx, tx, e, result.nodes)
			}
			return postpone(ctx, tx, e.ID, 2*time.Second, result.err != nil)
		case ready:
			if errors.Is(result.err, errTargetUnavailable) {
				return transitionCommand(ctx, tx, e.snapshot, failed, "environment.failed", "TARGET_UNAVAILABLE", "")
			}
			return postpone(ctx, tx, e.ID, 5*time.Second, result.err != nil)
		case failed:
			return transitionCommand(ctx, tx, e.snapshot, terminating, "environment.terminating", e.Reason, "")
		case resetting:
			if deadlineReached {
				return transitionCommand(ctx, tx, e.snapshot, terminating, "environment.terminating", "RESET_TIMEOUT", "")
			}
			if !result.cleaned {
				return postpone(ctx, tx, e.ID, 2*time.Second, result.err != nil)
			}
			if err := recordCleaned(ctx, tx, e); err != nil {
				return err
			}
			e.Generation++
			if err := insertGeneration(ctx, tx, e.ID, e.Generation); err != nil {
				return err
			}
			return r.startProvisioning(ctx, tx, e, now)
		case terminating:
			if !result.cleaned {
				return postpone(ctx, tx, e.ID, 2*time.Second, result.err != nil)
			}
			return r.markTerminated(ctx, tx, e)
		}
		return nil
	})
}

func (r reconciler) startProvisioning(ctx context.Context, tx pgx.Tx, e environment, now time.Time) error {
	if _, err := tx.Exec(ctx, `UPDATE environments SET generation=$2,deadline=$3 WHERE id=$1`,
		e.ID, e.Generation, now.Add(r.timeout)); err != nil {
		return err
	}
	return transitionCommand(ctx, tx, e.snapshot, provisioning, "environment.provisioning", "", "")
}

func (r reconciler) markReady(ctx context.Context, tx pgx.Tx, e environment, nodes map[string]resolvedNode) error {
	for name, n := range nodes {
		t := n.Target
		shell := t.Shell
		if shell == nil {
			shell = []string{}
		}
		if _, err := tx.Exec(ctx, `
			INSERT INTO environment_nodes(environment_id,generation,node_name,terminal_enabled,pod_name,pod_uid,container_name,shell)
			VALUES ($1,$2,$3,$4,$5,$6,$7,$8::jsonb)`,
			e.ID, e.Generation, name, n.Enabled, t.PodName, t.PodUID, t.ContainerName, shell); err != nil {
			return err
		}
	}
	if err := tx.QueryRow(ctx, `
		UPDATE environments SET expires_at=COALESCE(expires_at,clock_timestamp()+make_interval(secs=>ttl_seconds)),deadline=NULL
		WHERE id=$1 RETURNING expires_at`, e.ID).Scan(&e.ExpiresAt); err != nil {
		return err
	}
	return transitionCommand(ctx, tx, e.snapshot, ready, "environment.ready", "", "")
}

func recordCleaned(ctx context.Context, tx pgx.Tx, e environment) error {
	_, err := tx.Exec(ctx, `
		UPDATE environment_generations SET cleaned_at=clock_timestamp()
		WHERE environment_id=$1 AND generation=$2`, e.ID, e.Generation)
	return err
}

func (r reconciler) markTerminated(ctx context.Context, tx pgx.Tx, e environment) error {
	if err := recordCleaned(ctx, tx, e); err != nil {
		return err
	}
	if _, err := tx.Exec(ctx, `
		UPDATE resource_reservations SET released_at=clock_timestamp()
		WHERE environment_id=$1 AND released_at IS NULL`, e.ID); err != nil {
		return err
	}
	if err := transitionCommand(ctx, tx, e.snapshot, terminated, "environment.terminated", e.Reason, ""); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `DELETE FROM reconcile_jobs WHERE environment_id=$1`, e.ID)
	return err
}

func (r reconciler) targets(ctx context.Context, conn *pgxpool.Conn, e environment) ([]target, error) {
	rows, err := conn.Query(ctx, `
		SELECT pod_name,pod_uid FROM environment_nodes WHERE environment_id=$1 AND generation=$2`, e.ID, e.Generation)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (target, error) {
		var t target
		err := row.Scan(&t.PodName, &t.PodUID)
		return t, err
	})
}

func (k cluster) sweepOrphans(ctx context.Context, s store) error {
	return s.withWorkerLock(ctx, 92153, func(conn *pgxpool.Conn) error {
		opts := meta.ListOptions{LabelSelector: managedLabel + "=true", Limit: 100}
		for {
			namespaces, err := k.api.CoreV1().Namespaces().List(ctx, opts)
			if err != nil {
				return err
			}
			for _, ns := range namespaces.Items {
				e := environment{Namespace: ns.Name}
				err := conn.QueryRow(ctx, `
					SELECT environment_id,COALESCE(namespace_uid,'') FROM environment_generations
					WHERE namespace=$1 AND cleaned_at IS NOT NULL`, ns.Name).Scan(&e.ID, &e.UID)
				if errors.Is(err, pgx.ErrNoRows) {
					continue
				}
				if err != nil {
					return err
				}
				if _, err := k.cleanup(ctx, e); err != nil {
					slog.Error("orphan cleanup failed", "namespace", e.Namespace, "error", err)
				}
			}
			if namespaces.Continue == "" {
				return nil
			}
			opts.Continue = namespaces.Continue
		}
	})
}
