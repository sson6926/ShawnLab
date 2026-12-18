package com.infralab.service;

import static com.infralab.exception.LabProblem.conflict;
import static com.infralab.exception.LabProblem.missing;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class LearnerLabs {
    static final String PROVISION = "environment.provision.requested";
    static final String TERMINATE = "environment.terminate.requested";
    static final String RESET = "environment.reset.requested";
    private static final String CATALOG = """
            SELECT l.slug,l.title,l.description,l.difficulty,v.id AS version_id,v.introduction,
                   v.duration_seconds,v.environment_spec::text AS environment_spec
            FROM labs l JOIN lab_versions v ON v.lab_id=l.id
            WHERE l.status='PUBLISHED' AND v.status='PUBLISHED'
              AND v.environment_spec IS NOT NULL AND v.duration_seconds BETWEEN 1 AND 86400
            """;
    private static final String SESSIONS = """
            SELECT s.id,s.environment_id,l.slug,s.status,s.generation,s.expires_at,s.failure_code,s.revoked_at,
                   s.reset_command_id,s.reset_expected_generation,s.reset_failure_code
            FROM lab_sessions s JOIN lab_versions v ON v.id=s.lab_version_id JOIN labs l ON l.id=v.lab_id
            """;
    private final JdbcClient jdbc;
    private final TerminalAccessService terminal;
    private final JsonMapper json = JsonMapper.builder().build();
    private final boolean enabled;
    private final boolean resetEnabled;
    private final LabAudit audit;

    LearnerLabs(JdbcClient jdbc, TerminalAccessService terminal, LabAudit audit,
            @Value("${labs.enabled:false}") boolean enabled, @Value("${labs.reset-enabled:false}") boolean resetEnabled) {
        this.jdbc = jdbc;
        this.terminal = terminal;
        this.enabled = enabled;
        this.resetEnabled = resetEnabled;
        this.audit = audit;
    }

    public record Lab(String slug, String title, String description, String difficulty) {}
    public record Step(String title, String instruction, String hint) {}
    public record Detail(Lab lab, String introduction, int durationSeconds, List<Step> steps) {}
    public record Session(String id, String slug, String status, long generation, OffsetDateTime expiresAt,
                          String failureCode, String resetFailureCode) {}
    public record Submission(UUID id, String status, long generation, OffsetDateTime createdAt) {}
    public record Reset(String sessionId, UUID commandId, long generation, String status, OffsetDateTime expiresAt) {}
    private record Version(Lab lab, UUID id, String introduction, int seconds, JsonNode spec) {}
    record SessionRow(Session view, String environment, UUID resetCommand, Long resetGeneration, boolean revoked) {}

    public List<Lab> catalog() {
        return jdbc.sql(CATALOG + " ORDER BY l.title,l.slug").query(Lab.class).list();
    }

    public Detail detail(String slug) {
        var version = version(slug);
        return new Detail(version.lab(), version.introduction(), version.seconds(), steps(version.id()));
    }

    List<Step> steps(UUID version) {
        return jdbc.sql("SELECT title,instruction,hint FROM lab_steps WHERE lab_version_id=:version ORDER BY position")
                .param("version", version).query(Step.class).list();
    }

    private Version version(String slug) {
        return jdbc.sql(CATALOG + " AND l.slug=:slug").param("slug", slug).query((rs, n) ->
                new Version(new Lab(rs.getString("slug"), rs.getString("title"), rs.getString("description"),
                        rs.getString("difficulty")), rs.getObject("version_id", UUID.class),
                        rs.getString("introduction"), rs.getInt("duration_seconds"),
                        json.readTree(rs.getString("environment_spec"))))
                .optional().orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "Lab not found"));
    }

    @Transactional
    public Session start(UUID user, String slug) {
        requireEnabled();
        jdbc.sql("SELECT id FROM users WHERE id=:user AND status='ACTIVE' FOR NO KEY UPDATE")
                .param("user", user).query(UUID.class).optional()
                .orElseThrow(() -> problem(HttpStatus.FORBIDDEN, "Account is unavailable"));
        var active = activeRow(user);
        if (active != null) {
            if (active.view().slug().equals(slug)) {
                return active.view();
            }
            throw problem(HttpStatus.CONFLICT, "Finish your current lab before starting another");
        }
        jdbc.sql("SELECT id FROM labs WHERE slug=:slug FOR UPDATE").param("slug", slug)
                .query(UUID.class).optional().orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "Lab not found"));
        var version = version(slug);
        String session = UUID.randomUUID().toString();
        String environment = UUID.randomUUID().toString();
        jdbc.sql("""
                INSERT INTO lab_sessions(id,user_id,environment_id,lab_version_id)
                VALUES (:session,:user,:environment,:version)
                """).param("session", session).param("user", user).param("environment", environment)
                .param("version", version.id()).update();
        enqueue(session, environment, PROVISION, Map.of(
                "labVersionId", version.id(), "spec", version.spec(), "ttlSeconds", version.seconds()));
        return new Session(session, slug, "REQUESTED", 0, null, null, null);
    }

    public Session active(UUID user) {
        var row = activeRow(user);
        return row == null ? null : get(user, row.view().id());
    }

    private SessionRow activeRow(UUID user) {
        return jdbc.sql(SESSIONS + " WHERE s.user_id=:user AND s.status<>'TERMINATED'")
                .param("user", user).query(LearnerLabs::mapSession).optional().orElse(null);
    }

    public Session get(UUID user, String id) {
        var row = owned(user, id, false);
        refresh(row);
        return owned(user, id, false).view();
    }

    @Transactional
    public Session finish(UUID user, String id) {
        requireEnabled();
        var row = owned(user, id, true);
        terminate(row, "USER_REQUESTED_TERMINATION");
        return owned(user, id, false).view();
    }

    void refreshAdmin(String id) { refresh(adminRow(id, false)); }

    @Transactional
    public void finishAdmin(UUID actor, String id, String requestId) {
        requireEnabled();
        if (terminate(adminRow(id, true), "ADMIN_REQUESTED_TERMINATION")) {
            audit.record(actor, "LAB_SESSION_TERMINATED", id, requestId);
        }
    }

    private SessionRow adminRow(String id, boolean lock) {
        return jdbc.sql(SESSIONS + " WHERE s.id=:id" + (lock ? " FOR UPDATE OF s" : ""))
                .param("id", id).query(LearnerLabs::mapSession).optional()
                .orElseThrow(() -> missing("SESSION_NOT_FOUND", "Lab session was not found."));
    }

    private boolean terminate(SessionRow row, String reason) {
        if (List.of("TERMINATING", "TERMINATED").contains(row.view().status())) return false;
        String id = row.view().id();
        jdbc.sql("""
                UPDATE lab_sessions SET status='TERMINATING',revoked_at=clock_timestamp(),termination_started_at=clock_timestamp(),
                    reset_command_id=NULL,reset_requested_at=NULL,reset_checked_at=NULL,reset_expected_generation=NULL WHERE id=:id
                """).param("id", id).update();
        jdbc.sql("""
                UPDATE lab_submissions SET status='ERROR',failure_code='ENVIRONMENT_CHANGED',completed_at=clock_timestamp(),
                    lease_until=NULL WHERE session_id=:id AND status='PENDING'
                """).param("id", id).update();
        enqueue(id, row.environment(), TERMINATE, Map.of("reason", reason));
        return true;
    }

    @Transactional
    public Reset reset(UUID user, String id, long generation) {
        requireEnabled();
        if (!resetEnabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Lab reset is disabled");
        refresh(owned(user, id, false));
        var row = owned(user, id, true);
        var session = row.view();
        if (row.resetCommand() != null && java.util.Objects.equals(row.resetGeneration(), generation)) {
            return new Reset(id, row.resetCommand(), generation, "RESETTING", session.expiresAt());
        }
        if (session.expiresAt() != null && !session.expiresAt().isAfter(OffsetDateTime.now())) {
            throw conflict("SESSION_EXPIRED", "The lab session has expired.");
        }
        if (generation != session.generation()) throw conflict("GENERATION_MISMATCH", "Refresh the environment generation.");
        if (!"READY".equals(session.status()) || row.revoked() || session.expiresAt() == null) {
            throw conflict("SESSION_NOT_READY", "The environment is not ready for reset.");
        }
        if (jdbc.sql("SELECT EXISTS(SELECT 1 FROM lab_submissions WHERE session_id=:id AND status='PENDING')")
                .param("id", id).query(Boolean.class).single()) throw conflict("SUBMISSION_PENDING", "A submission is still being checked.");
        UUID command = enqueue(id, row.environment(), RESET, Map.of("expectedGeneration", generation));
        jdbc.sql("""
                UPDATE lab_sessions SET reset_command_id=:command,reset_expected_generation=:generation,
                    reset_requested_at=clock_timestamp(),reset_checked_at=NULL,reset_failure_code=NULL WHERE id=:id
                """).param("command", command).param("generation", generation).param("id", id).update();
        return new Reset(id, command, generation, "RESETTING", session.expiresAt());
    }

    void rejectReset(String environment, UUID command, String reason) {
        jdbc.sql("""
                UPDATE lab_sessions SET reset_command_id=NULL,reset_expected_generation=NULL,reset_requested_at=NULL,
                    reset_checked_at=NULL,reset_failure_code=:reason
                WHERE environment_id=:environment AND reset_command_id=:command
                """).param("reason", reason).param("environment", environment).param("command", command).update();
    }

    public Submission submit(UUID user, String id) {
        requireEnabled();
        var session = get(user, id);
        if (!"READY".equals(session.status()) || session.expiresAt() == null
                || !session.expiresAt().isAfter(OffsetDateTime.now())) {
            throw problem(HttpStatus.CONFLICT, "Lab is not ready for submission");
        }
        UUID attempt = UUID.randomUUID();
        return jdbc.sql("""
                WITH ready_session AS (
                    SELECT id,generation FROM lab_sessions
                    WHERE id=:id AND status='READY' AND revoked_at IS NULL AND reset_command_id IS NULL AND generation=:generation
                      AND expires_at>clock_timestamp() FOR UPDATE
                )
                INSERT INTO lab_submissions(id,session_id,generation,status)
                SELECT :attempt,id,generation,'PENDING' FROM ready_session
                ON CONFLICT (session_id) WHERE status='PENDING' DO UPDATE SET session_id=excluded.session_id
                RETURNING id,status,generation,created_at
                """).param("id", id).param("attempt", attempt).param("generation", session.generation())
                .query(Submission.class).optional()
                .orElseThrow(() -> problem(HttpStatus.CONFLICT, "Lab is not ready for submission"));
    }

    SessionRow owned(UUID user, String id, boolean lock) {
        return jdbc.sql(SESSIONS + " WHERE s.id=:id AND s.user_id=:user" + (lock ? " FOR UPDATE OF s" : ""))
                .param("id", id).param("user", user).query(LearnerLabs::mapSession).optional()
                .orElseThrow(() -> missing("SESSION_NOT_FOUND", "Lab session was not found."));
    }

    private static SessionRow mapSession(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        UUID pending = rs.getObject("reset_command_id", UUID.class);
        return new SessionRow(new Session(rs.getString("id"), rs.getString("slug"), pending == null ? rs.getString("status") : "RESETTING",
                rs.getLong("generation"), rs.getObject("expires_at", OffsetDateTime.class), rs.getString("failure_code"),
                rs.getString("reset_failure_code")), rs.getString("environment_id"), pending,
                rs.getObject("reset_expected_generation", Long.class), rs.getObject("revoked_at", OffsetDateTime.class) != null);
    }

    void refresh(SessionRow row) {
        if ("TERMINATED".equals(row.view().status())) return;
        try {
            var snapshot = terminal.environment(row.environment());
            if (row.view().id().equals(snapshot.sessionId())) {
                project(row.environment(), snapshot.status(), snapshot.generation(), snapshot.revision(),
                        snapshot.expiresAt(), null);
            }
        } catch (ResponseStatusException ignored) {
            // A queued provision may not exist yet. Keep the last confirmed lifecycle state.
        }
    }

    void project(String environment, String status, long generation, long revision, OffsetDateTime expires, String reason) {
        if (!List.of("REQUESTED", "PROVISIONING", "READY", "RESETTING", "FAILED", "TERMINATING", "TERMINATED")
                .contains(status)) return;
        String resetDone = "(:status IN ('FAILED','TERMINATING','TERMINATED') OR (:status='READY' AND :generation>reset_expected_generation))";
        jdbc.sql("""
                UPDATE lab_sessions SET
                    status=CASE WHEN status='TERMINATING' AND :status<>'TERMINATED' THEN status ELSE :status END,
                    generation=:generation,revision=:revision,expires_at=:expires,
                    ready_at=CASE WHEN :status='READY' THEN COALESCE(ready_at,clock_timestamp()) ELSE ready_at END,
                    termination_started_at=CASE WHEN :status='TERMINATING' THEN COALESCE(termination_started_at,clock_timestamp()) ELSE termination_started_at END,
                    ended_at=CASE WHEN :status='TERMINATED' THEN COALESCE(ended_at,clock_timestamp()) ELSE ended_at END,
                    reset_command_id=CASE WHEN %1$s THEN NULL ELSE reset_command_id END,
                    reset_expected_generation=CASE WHEN %1$s THEN NULL ELSE reset_expected_generation END,
                    reset_requested_at=CASE WHEN %1$s THEN NULL ELSE reset_requested_at END,
                    reset_checked_at=CASE WHEN %1$s THEN NULL ELSE reset_checked_at END,
                    failure_code=CASE WHEN :status IN ('FAILED','TERMINATING','TERMINATED')
                                     THEN COALESCE(:reason,failure_code) ELSE NULL END
                WHERE environment_id=:environment AND lab_version_id IS NOT NULL AND (
                    (revision<:revision AND status<>'TERMINATED')
                    OR (revision=:revision AND status=:status AND :reason IS NOT NULL
                        AND status IN ('FAILED','TERMINATING','TERMINATED') AND failure_code IS NULL)
                )
                """.formatted(resetDone)).param("environment", environment).param("status", status).param("generation", generation)
                .param("revision", revision).param("expires", expires, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("reason", reason, java.sql.Types.VARCHAR).update();
    }

    private UUID enqueue(String session, String environment, String type, Map<String, ?> payload) {
        UUID id = UUID.randomUUID();
        String body = json.writeValueAsString(Map.of("commandId", id, "type", type, "schemaVersion", 1,
                "sessionId", session, "environmentId", environment, "payload", payload));
        jdbc.sql("""
                INSERT INTO lab_environment_commands(command_id,session_id,routing_key,body)
                VALUES (:id,:session,:type,CAST(:body AS jsonb))
                """).param("id", id).param("session", session).param("type", type).param("body", body).update();
        return id;
    }

    private void requireEnabled() {
        if (!enabled) throw problem(HttpStatus.SERVICE_UNAVAILABLE, "Lab provisioning is disabled");
    }

    private static ResponseStatusException problem(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
