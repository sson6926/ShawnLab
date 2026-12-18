package com.infralab.service;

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
    private static final String CATALOG = """
            SELECT l.slug,l.title,l.description,l.difficulty,v.id AS version_id,v.introduction,
                   v.duration_seconds,v.environment_spec::text AS environment_spec
            FROM labs l JOIN lab_versions v ON v.lab_id=l.id
            WHERE l.status='PUBLISHED' AND v.status='PUBLISHED'
              AND v.environment_spec IS NOT NULL AND v.duration_seconds BETWEEN 1 AND 86400
            """;
    private static final String SESSIONS = """
            SELECT s.id,s.environment_id,l.slug,s.status,s.generation,s.expires_at,s.failure_code
            FROM lab_sessions s JOIN lab_versions v ON v.id=s.lab_version_id JOIN labs l ON l.id=v.lab_id
            """;
    private final JdbcClient jdbc;
    private final TerminalAccessService terminal;
    private final JsonMapper json = JsonMapper.builder().build();
    private final boolean enabled;

    LearnerLabs(JdbcClient jdbc, TerminalAccessService terminal, @Value("${labs.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.terminal = terminal;
        this.enabled = enabled;
    }

    public record Lab(String slug, String title, String description, String difficulty) {}
    public record Step(String title, String instruction, String hint) {}
    public record Detail(Lab lab, String introduction, int durationSeconds, List<Step> steps) {}
    public record Session(String id, String slug, String status, long generation, OffsetDateTime expiresAt,
                          String failureCode) {}
    public record Submission(UUID id, String status, long generation, OffsetDateTime createdAt) {}
    private record Version(Lab lab, UUID id, String introduction, int seconds, JsonNode spec) {}
    record SessionRow(Session view, String environment) {}

    public List<Lab> catalog() {
        return jdbc.sql(CATALOG + " ORDER BY l.title,l.slug").query(Lab.class).list();
    }

    public Detail detail(String slug) {
        var version = version(slug);
        var steps = jdbc.sql("""
                SELECT title,instruction,hint FROM lab_steps WHERE lab_version_id=:version ORDER BY position
                """).param("version", version.id()).query(Step.class).list();
        return new Detail(version.lab(), version.introduction(), version.seconds(), steps);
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
        jdbc.sql("SELECT id FROM users WHERE id=:user AND status='ACTIVE' FOR UPDATE")
                .param("user", user).query(UUID.class).optional()
                .orElseThrow(() -> problem(HttpStatus.FORBIDDEN, "Account is unavailable"));
        var active = activeRow(user);
        if (active != null) {
            if (active.view().slug().equals(slug)) {
                return active.view();
            }
            throw problem(HttpStatus.CONFLICT, "Finish your current lab before starting another");
        }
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
        return new Session(session, slug, "REQUESTED", 0, null, null);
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
        if (!List.of("TERMINATING", "TERMINATED").contains(row.view().status())) {
            jdbc.sql("""
                    UPDATE lab_sessions SET status='TERMINATING',revoked_at=clock_timestamp() WHERE id=:id
                    """).param("id", id).update();
            enqueue(id, row.environment(), TERMINATE, Map.of("reason", "USER_REQUESTED_TERMINATION"));
        }
        return owned(user, id, false).view();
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
                    WHERE id=:id AND status='READY' AND revoked_at IS NULL AND generation=:generation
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

    public Submission submission(UUID user, String session, UUID id) {
        owned(user, session, false);
        return jdbc.sql("""
                SELECT id,status,generation,created_at FROM lab_submissions WHERE id=:id AND session_id=:session
                """).param("id", id).param("session", session).query(Submission.class).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "Submission not found"));
    }

    private SessionRow owned(UUID user, String id, boolean lock) {
        return jdbc.sql(SESSIONS + " WHERE s.id=:id AND s.user_id=:user" + (lock ? " FOR UPDATE OF s" : ""))
                .param("id", id).param("user", user).query(LearnerLabs::mapSession).optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "Lab session not found"));
    }

    private static SessionRow mapSession(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new SessionRow(new Session(rs.getString("id"), rs.getString("slug"), rs.getString("status"),
                rs.getLong("generation"), rs.getObject("expires_at", OffsetDateTime.class), rs.getString("failure_code")),
                rs.getString("environment_id"));
    }

    private void refresh(SessionRow row) {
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
        jdbc.sql("""
                UPDATE lab_sessions SET
                    status=CASE WHEN status='TERMINATING' AND :status<>'TERMINATED' THEN status ELSE :status END,
                    generation=:generation,revision=:revision,expires_at=:expires,
                    failure_code=CASE WHEN :status IN ('FAILED','TERMINATING','TERMINATED')
                                     THEN COALESCE(:reason,failure_code) ELSE NULL END
                WHERE environment_id=:environment AND lab_version_id IS NOT NULL AND (
                    (revision<:revision AND status<>'TERMINATED')
                    OR (revision=:revision AND status=:status AND :reason IS NOT NULL
                        AND status IN ('FAILED','TERMINATING','TERMINATED') AND failure_code IS NULL)
                )
                """).param("environment", environment).param("status", status).param("generation", generation)
                .param("revision", revision).param("expires", expires, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("reason", reason, java.sql.Types.VARCHAR).update();
    }

    private void enqueue(String session, String environment, String type, Map<String, ?> payload) {
        UUID id = UUID.randomUUID();
        String body = json.writeValueAsString(Map.of("commandId", id, "type", type, "schemaVersion", 1,
                "sessionId", session, "environmentId", environment, "payload", payload));
        jdbc.sql("""
                INSERT INTO lab_environment_commands(command_id,session_id,routing_key,body)
                VALUES (:id,:session,:type,CAST(:body AS jsonb))
                """).param("id", id).param("session", session).param("type", type).param("body", body).update();
    }

    private void requireEnabled() {
        if (!enabled) throw problem(HttpStatus.SERVICE_UNAVAILABLE, "Lab provisioning is disabled");
    }

    private static ResponseStatusException problem(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
