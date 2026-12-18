package main

import (
	"bytes"
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed schema.sql
var schema string

var errCommandConflict = errors.New("commandId already used for a different command")

type store struct {
	db      *pgxpool.Pool
	timeout time.Duration
}

func (s store) initialize(ctx context.Context, capacity budget) error {
	return pgx.BeginFunc(ctx, s.db, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, "SELECT pg_advisory_xact_lock(92151)"); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, schema); err != nil {
			return err
		}
		if _, err := tx.Exec(ctx, `
			INSERT INTO capacity_pools(id,cpu,memory,pods,labs) VALUES (1,$1,$2,$3,$4)
			ON CONFLICT (id) DO NOTHING`, capacity.CPU, capacity.Memory, capacity.Pods, capacity.Labs); err != nil {
			return err
		}
		var existing budget
		err := tx.QueryRow(ctx, `SELECT cpu,memory,pods,labs FROM capacity_pools WHERE id=1`).
			Scan(&existing.CPU, &existing.Memory, &existing.Pods, &existing.Labs)
		if err == nil && existing != capacity {
			return errors.New("configured capacity differs from existing capacity_pools row")
		}
		return err
	})
}

func (s store) apply(ctx context.Context, c command, hash []byte) error {
	return pgx.BeginFunc(ctx, s.db, func(tx pgx.Tx) error {
		insert, err := tx.Exec(ctx, `
			INSERT INTO processed_commands(command_id,payload_hash,environment_id) VALUES ($1,$2,$3)
			ON CONFLICT DO NOTHING`, c.ID, hash, c.EnvironmentID)
		if err != nil {
			return err
		}
		if insert.RowsAffected() == 0 {
			var previous []byte
			if err := tx.QueryRow(ctx, `SELECT payload_hash FROM processed_commands WHERE command_id=$1`, c.ID).
				Scan(&previous); err != nil {
				return err
			}
			if !bytes.Equal(previous, hash) {
				return errCommandConflict
			}
			return nil
		}
		// Serialize commands that can create the same environment, including tombstones.
		if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock(hashtextextended($1, 92152))`, c.EnvironmentID); err != nil {
			return err
		}
		var e snapshot
		e.ID = c.EnvironmentID
		var expired bool
		err = tx.QueryRow(ctx, `
			SELECT session_id,generation,revision,status,expires_at,COALESCE(expires_at<=clock_timestamp(),false)
			FROM environments WHERE id=$1 FOR UPDATE`, c.EnvironmentID).
			Scan(&e.SessionID, &e.Generation, &e.Revision, &e.Status, &e.ExpiresAt, &expired)
		missing := errors.Is(err, pgx.ErrNoRows)
		if err != nil && !missing {
			return err
		}
		if missing {
			e.SessionID = c.SessionID
		}
		reject := func(reason string) error {
			if _, err := tx.Exec(ctx, `UPDATE processed_commands SET outcome=$2 WHERE command_id=$1`, c.ID, reason); err != nil {
				return err
			}
			return emit(ctx, tx, e, "environment.command.rejected", reason, c.ID)
		}
		if e.SessionID != c.SessionID {
			return reject("SESSION_MISMATCH")
		}
		switch c.Type {
		case provisionCommand:
			if !missing {
				return reject("ENVIRONMENT_ALREADY_EXISTS")
			}
			var p provisionPayload
			if err := json.Unmarshal(c.Payload, &p); err != nil {
				return err
			}
			if _, err := tx.Exec(ctx, `
				INSERT INTO environments(id,session_id,lab_version_id,spec,status,generation,revision,ttl_seconds,deadline)
				VALUES ($1,$2,$3,$4,'REQUESTED',1,1,$5,clock_timestamp()+make_interval(secs=>$6))`,
				e.ID, e.SessionID, p.LabVersionID, p.Spec, p.TTLSeconds, s.timeout.Seconds()); err != nil {
				return err
			}
			if err := insertGeneration(ctx, tx, e.ID, 1); err != nil {
				return err
			}
			return schedule(ctx, tx, e.ID)
		case resetCommand:
			var p resetPayload
			if err := json.Unmarshal(c.Payload, &p); err != nil {
				return err
			}
			switch {
			case missing:
				return reject("ENVIRONMENT_NOT_FOUND")
			case expired:
				return reject("ENVIRONMENT_EXPIRED")
			case e.Generation != p.Generation:
				return reject("GENERATION_MISMATCH")
			case e.Status != ready:
				return reject("INVALID_STATE")
			}
			if _, err := tx.Exec(ctx, `UPDATE environments SET deadline=clock_timestamp()+make_interval(secs=>$2)
				WHERE id=$1`, e.ID, s.timeout.Seconds()); err != nil {
				return err
			}
			return transitionCommand(ctx, tx, e, resetting, "environment.resetting", "USER_REQUESTED_RESET", c.ID)
		case terminateCommand:
			var p terminatePayload
			if err := json.Unmarshal(c.Payload, &p); err != nil {
				return err
			}
			if missing {
				e.Status, e.Revision = terminated, 1
				if _, err := tx.Exec(ctx, `
					INSERT INTO environments(id,session_id,status,generation,revision,reason)
					VALUES ($1,$2,'TERMINATED',0,1,$3)`, e.ID, e.SessionID, p.Reason); err != nil {
					return err
				}
				return emit(ctx, tx, e, "environment.terminated", p.Reason, c.ID)
			}
			if e.Status == terminated || e.Status == terminating {
				return nil
			}
			if expired {
				p.Reason = "ENVIRONMENT_EXPIRED"
			}
			return transitionCommand(ctx, tx, e, terminating, "environment.terminating", p.Reason, c.ID)
		}
		return errors.New("unsupported command")
	})
}

func transitionCommand(ctx context.Context, tx pgx.Tx, e snapshot, next, key, reason, commandID string) error {
	e.Status, e.Revision = next, e.Revision+1
	if _, err := tx.Exec(ctx, `
		UPDATE environments SET status=$2,revision=$3,reason=$4,updated_at=clock_timestamp()
		WHERE id=$1`, e.ID, e.Status, e.Revision, reason); err != nil {
		return err
	}
	if err := schedule(ctx, tx, e.ID); err != nil {
		return err
	}
	return emit(ctx, tx, e, key, reason, commandID)
}

func schedule(ctx context.Context, tx pgx.Tx, id string) error {
	_, err := tx.Exec(ctx, `
		INSERT INTO reconcile_jobs(environment_id) VALUES ($1)
		ON CONFLICT (environment_id) DO UPDATE SET run_after=now(), attempts=0`, id)
	return err
}

func insertGeneration(ctx context.Context, tx pgx.Tx, id string, generation int64) error {
	_, err := tx.Exec(ctx, `
		INSERT INTO environment_generations(environment_id,generation,namespace) VALUES ($1,$2,$3)`,
		id, generation, namespaceFor(id, generation))
	return err
}

func emit(ctx context.Context, tx pgx.Tx, e snapshot, key, reason, commandID string) error {
	_, err := tx.Exec(ctx, `
		WITH event AS (SELECT gen_random_uuid() AS id)
		INSERT INTO outbox_events(event_id,routing_key,payload)
		SELECT id,$1::text,jsonb_build_object(
			'eventId',id,'eventType',$1::text,'eventVersion',1,'environmentId',$2::text,
			'generation',$3::bigint,'revision',$4::bigint,'occurredAt',clock_timestamp(),
			'data',jsonb_strip_nulls(jsonb_build_object(
				'sessionId',$5::text,'status',NULLIF($6::text,''),'expiresAt',$7::timestamptz,
				'reason',NULLIF($8::text,''),'commandId',NULLIF($9::text,''))))
		FROM event`, key, e.ID, e.Generation, e.Revision, e.SessionID, e.Status, e.ExpiresAt, reason, commandID)
	return err
}

func (s store) readSnapshot(ctx context.Context, id string) (snapshot, error) {
	e := snapshot{ID: id}
	err := s.db.QueryRow(ctx, `
		SELECT session_id,generation,revision,status,expires_at FROM environments WHERE id=$1`, id).
		Scan(&e.SessionID, &e.Generation, &e.Revision, &e.Status, &e.ExpiresAt)
	return e, err
}

type terminalLookup struct {
	snapshot
	Expired bool
	Node    *resolvedNode
}

func (s store) lookupTerminal(ctx context.Context, id, node string) (terminalLookup, error) {
	e := terminalLookup{snapshot: snapshot{ID: id}}
	var n []byte
	err := s.db.QueryRow(ctx, `
		SELECT e.session_id,e.generation,e.revision,e.status,e.expires_at,
			COALESCE(e.expires_at<=clock_timestamp(),false),
			CASE WHEN n.node_name IS NOT NULL THEN jsonb_build_object(
				'Enabled',n.terminal_enabled,'Target',jsonb_build_object(
					'namespace',g.namespace,'podName',n.pod_name,'podUid',n.pod_uid,
					'containerName',n.container_name,'shell',n.shell)) END
		FROM environments e
		LEFT JOIN environment_generations g ON g.environment_id=e.id AND g.generation=e.generation
		LEFT JOIN environment_nodes n ON n.environment_id=e.id AND n.generation=e.generation AND n.node_name=$2
		WHERE e.id=$1`, id, node).
		Scan(&e.SessionID, &e.Generation, &e.Revision, &e.Status, &e.ExpiresAt, &e.Expired, &n)
	if err == nil && n != nil {
		err = json.Unmarshal(n, &e.Node)
	}
	return e, err
}

func (s store) withWorkerLock(ctx context.Context, key int64, run func(*pgxpool.Conn) error) error {
	conn, err := s.db.Acquire(ctx)
	if err != nil {
		return err
	}
	defer conn.Release()
	var locked bool
	if err := conn.QueryRow(ctx, `SELECT pg_try_advisory_lock($1)`, key).Scan(&locked); err != nil {
		// The server may have acquired the lock before the client lost the result.
		conn.Hijack().Close(context.Background())
		return err
	}
	if !locked {
		return nil
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		var unlocked bool
		if err := conn.QueryRow(cleanup, `SELECT pg_advisory_unlock($1)`, key).Scan(&unlocked); err != nil || !unlocked {
			conn.Hijack().Close(cleanup)
		}
	}()
	return run(conn)
}

func (s store) readJob(ctx context.Context, conn *pgxpool.Conn) (environment, error) {
	var e environment
	err := conn.QueryRow(ctx, `
		SELECT e.id,e.session_id,e.generation,e.revision,e.status,e.expires_at,e.deadline,
			e.spec,g.namespace,COALESCE(g.namespace_uid,''),e.reason
		FROM reconcile_jobs j JOIN environments e ON e.id=j.environment_id
		JOIN environment_generations g ON g.environment_id=e.id AND g.generation=e.generation
		WHERE j.run_after<=clock_timestamp() OR
			(e.expires_at<=clock_timestamp() AND e.status NOT IN ('TERMINATING','TERMINATED')) OR
			(e.deadline<=clock_timestamp() AND e.status IN ('REQUESTED','PROVISIONING','RESETTING'))
		ORDER BY COALESCE(e.expires_at<=clock_timestamp() AND e.status<>'TERMINATING',false) DESC,
			j.run_after, e.id LIMIT 1`).
		Scan(&e.ID, &e.SessionID, &e.Generation, &e.Revision, &e.Status, &e.ExpiresAt,
			&e.Deadline, &e.Spec, &e.Namespace, &e.UID, &e.Reason)
	return e, err
}

func lockRevision(ctx context.Context, tx pgx.Tx, e environment) (time.Time, bool, error) {
	var revision int64
	var now time.Time
	err := tx.QueryRow(ctx, `SELECT revision,clock_timestamp() FROM environments WHERE id=$1 FOR UPDATE`, e.ID).
		Scan(&revision, &now)
	return now, revision == e.Revision, err
}

func postpone(ctx context.Context, tx pgx.Tx, id string, interval time.Duration, retry bool) error {
	_, err := tx.Exec(ctx, `
		UPDATE reconcile_jobs SET attempts=CASE WHEN $3 THEN attempts+1 ELSE 0 END,
			run_after=clock_timestamp()+make_interval(secs=>$2::
			double precision * CASE WHEN $3 THEN LEAST(16,power(2,LEAST(attempts,4))) ELSE 1 END)
		WHERE environment_id=$1`, id, interval.Seconds(), retry)
	return err
}

func (s store) reserve(ctx context.Context, tx pgx.Tx, e environment) (bool, error) {
	var max, used budget
	if err := tx.QueryRow(ctx, `SELECT cpu,memory,pods,labs FROM capacity_pools WHERE id=1 FOR UPDATE`).
		Scan(&max.CPU, &max.Memory, &max.Pods, &max.Labs); err != nil {
		return false, err
	}
	if err := tx.QueryRow(ctx, `
		SELECT COALESCE(sum(cpu),0),COALESCE(sum(memory),0),COALESCE(sum(pods),0),COALESCE(sum(labs),0)
		FROM resource_reservations WHERE pool_id=1 AND released_at IS NULL`).
		Scan(&used.CPU, &used.Memory, &used.Pods, &used.Labs); err != nil {
		return false, err
	}
	want := e.Spec.resources()
	if want.CPU > max.CPU-used.CPU || want.Memory > max.Memory-used.Memory ||
		want.Pods > max.Pods-used.Pods || want.Labs > max.Labs-used.Labs {
		return false, nil
	}
	tag, err := tx.Exec(ctx, `
		INSERT INTO resource_reservations(environment_id,pool_id,cpu,memory,pods,labs)
		VALUES ($1,1,$2,$3,$4,$5)`, e.ID, want.CPU, want.Memory, want.Pods, want.Labs)
	if err == nil && tag.RowsAffected() != 1 {
		err = fmt.Errorf("reservation not created for %s", e.ID)
	}
	return err == nil, err
}
