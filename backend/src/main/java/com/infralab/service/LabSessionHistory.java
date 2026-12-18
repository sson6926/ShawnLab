package com.infralab.service;

import static com.infralab.exception.LabProblem.missing;

import com.infralab.dto.PageResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class LabSessionHistory {
    static final String EFFECTIVE_STATUS = "CASE WHEN s.reset_command_id IS NOT NULL THEN 'RESETTING' ELSE s.status END";
    private static final String JOIN = " FROM lab_sessions s JOIN lab_versions v ON v.id=s.lab_version_id JOIN labs l ON l.id=v.lab_id ";
    private static final String SELECT = """
            SELECT s.*,l.id AS lab_id,l.slug,l.title,v.version_number,
                   (SELECT status FROM lab_submissions WHERE session_id=s.id ORDER BY created_at DESC,id DESC LIMIT 1) AS latest,
            """ + EFFECTIVE_STATUS + " AS visible_status " + JOIN;
    private static final String SORT = " ORDER BY s.created_at DESC NULLS LAST,s.id DESC LIMIT :size OFFSET :offset";
    private final JdbcClient jdbc;
    private final LearnerLabs labs;
    private final JsonMapper json = JsonMapper.builder().build();

    LabSessionHistory(JdbcClient jdbc, LearnerLabs labs) { this.jdbc = jdbc; this.labs = labs; }

    public enum Status { REQUESTED, PROVISIONING, READY, RESETTING, FAILED, TERMINATING, TERMINATED }
    public record SessionHistoryItem(String id, String slug, String title, int versionNumber, String status, long generation,
            OffsetDateTime createdAt, OffsetDateTime endedAt, String latestSubmissionStatus) {}
    public record AdminSession(String id, String slug, String title, int versionNumber, String status, long generation,
            OffsetDateTime createdAt, OffsetDateTime endedAt, String latestSubmissionStatus, UUID userId, UUID labId,
            UUID versionId, String environmentId, long revision, OffsetDateTime expiresAt, String failureCode,
            String resetFailureCode, UUID pendingCommandId) {}
    public record SessionLab(UUID versionId, int versionNumber, LearnerLabs.Lab lab, String introduction,
            int durationSeconds, List<LearnerLabs.Step> steps, List<String> terminalNodes) {}
    public record CheckResult(String stepKey, String name, String status, String message) {}
    public record SubmissionResult(UUID id, String status, long generation, OffsetDateTime createdAt,
            OffsetDateTime completedAt, String failureCode, List<CheckResult> checks) {}
    public record Operations(long unpublishedCommands, long oldestCommandSeconds, long overdueResets,
            long pendingSubmissions, long oldestSubmissionSeconds, double averageProvisionSeconds,
            double averageCleanupSeconds, long completedSubmissions, long gradingErrors) {}

    public Operations operations() {
        return jdbc.sql("""
                SELECT
                  (SELECT count(*) FROM lab_environment_commands WHERE published_at IS NULL),
                  (SELECT COALESCE(extract(epoch FROM clock_timestamp()-min(created_at)),0)::bigint
                      FROM lab_environment_commands WHERE published_at IS NULL),
                  (SELECT count(*) FROM lab_sessions WHERE reset_requested_at<clock_timestamp()-interval '120 seconds'),
                  (SELECT count(*) FROM lab_submissions WHERE status='PENDING'),
                  (SELECT COALESCE(extract(epoch FROM clock_timestamp()-min(created_at)),0)::bigint
                      FROM lab_submissions WHERE status='PENDING'),
                  (SELECT COALESCE(avg(extract(epoch FROM ready_at-created_at)),0)
                      FROM lab_sessions WHERE ready_at>clock_timestamp()-interval '24 hours'),
                  (SELECT COALESCE(avg(extract(epoch FROM ended_at-termination_started_at)),0)
                      FROM lab_sessions WHERE ended_at>clock_timestamp()-interval '24 hours'),
                  (SELECT count(*) FROM lab_submissions WHERE completed_at>clock_timestamp()-interval '24 hours'),
                  (SELECT count(*) FROM lab_submissions WHERE status='ERROR' AND completed_at>clock_timestamp()-interval '24 hours')
                """).query((r, n) -> new Operations(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5),
                        r.getDouble(6), r.getDouble(7), r.getLong(8), r.getLong(9))).single();
    }

    @Transactional(readOnly = true)
    public PageResponse<SessionHistoryItem> learner(UUID user, int page, int size, Status status, String slug) {
        String filter = " WHERE s.user_id=:user AND l.slug=COALESCE(:slug,l.slug) AND " + stateFilter();
        var content = learnerQuery(SELECT + filter + SORT, user, status, slug)
                .param("size", size).param("offset", (long) page * size).query(LabSessionHistory::history).list();
        long total = learnerQuery("SELECT count(*)" + JOIN + filter, user, status, slug).query(Long.class).single();
        return page(content, page, size, total);
    }

    @Transactional(readOnly = true)
    public PageResponse<AdminSession> admin(int page, int size, Status status, UUID lab, UUID user) {
        String filter = " WHERE l.id=COALESCE(CAST(:lab AS uuid),l.id) AND s.user_id=COALESCE(CAST(:user AS uuid),s.user_id) AND "
                + stateFilter();
        var content = adminQuery(SELECT + filter + SORT, status, lab, user)
                .param("size", size).param("offset", (long) page * size).query(LabSessionHistory::admin).list();
        long total = adminQuery("SELECT count(*)" + JOIN + filter, status, lab, user).query(Long.class).single();
        return page(content, page, size, total);
    }

    public AdminSession adminDetail(String id) {
        labs.refreshAdmin(id);
        return jdbc.sql(SELECT + " WHERE s.id=:id").param("id", id).query(LabSessionHistory::admin).optional()
                .orElseThrow(LabSessionHistory::sessionMissing);
    }

    public SessionLab sessionLab(UUID user, String id) {
        return jdbc.sql("""
                SELECT l.slug,l.title,l.description,l.difficulty,v.id,v.version_number,v.introduction,v.duration_seconds,v.environment_spec
                """ + JOIN + " WHERE s.id=:id AND s.user_id=:user").param("id", id).param("user", user).query((r, n) -> {
                    UUID version = r.getObject("id", UUID.class);
                    var nodes = new ArrayList<String>();
                    for (JsonNode node : json.readTree(r.getString("environment_spec")).path("nodes")) {
                        if (node.path("terminalEnabled").asBoolean()) nodes.add(node.path("name").asText());
                    }
                    var lab = new LearnerLabs.Lab(r.getString("slug"), r.getString("title"), r.getString("description"), r.getString("difficulty"));
                    return new SessionLab(version, r.getInt("version_number"), lab, r.getString("introduction"),
                            r.getInt("duration_seconds"), labs.steps(version), nodes);
                }).optional().orElseThrow(LabSessionHistory::sessionMissing);
    }

    @Transactional(readOnly = true)
    public PageResponse<SubmissionResult> submissions(UUID user, String id, int page, int size) {
        labs.owned(user, id, false);
        var content = jdbc.sql("""
                SELECT * FROM lab_submissions WHERE session_id=:id ORDER BY created_at DESC,id DESC LIMIT :size OFFSET :offset
                """).param("id", id).param("size", size).param("offset", (long) page * size).query(this::submission).list();
        long total = jdbc.sql("SELECT count(*) FROM lab_submissions WHERE session_id=:id").param("id", id).query(Long.class).single();
        return page(content, page, size, total);
    }

    public SubmissionResult submission(UUID user, String session, UUID id) {
        labs.owned(user, session, false);
        return jdbc.sql("SELECT * FROM lab_submissions WHERE id=:id AND session_id=:session")
                .param("id", id).param("session", session).query(this::submission).optional()
                .orElseThrow(() -> missing("SUBMISSION_NOT_FOUND", "Submission was not found."));
    }

    private SubmissionResult submission(ResultSet r, int row) throws SQLException {
        return new SubmissionResult(r.getObject("id", UUID.class), r.getString("status"), r.getLong("generation"),
                time(r, "created_at"), time(r, "completed_at"), r.getString("failure_code"),
                json.readValue(r.getString("checks"), new TypeReference<List<CheckResult>>() {}));
    }

    private static SessionHistoryItem history(ResultSet r, int row) throws SQLException {
        return new SessionHistoryItem(r.getString("id"), r.getString("slug"), r.getString("title"), r.getInt("version_number"),
                r.getString("visible_status"), r.getLong("generation"), time(r, "created_at"), time(r, "ended_at"), r.getString("latest"));
    }

    private static AdminSession admin(ResultSet r, int row) throws SQLException {
        return new AdminSession(r.getString("id"), r.getString("slug"), r.getString("title"), r.getInt("version_number"),
                r.getString("visible_status"), r.getLong("generation"), time(r, "created_at"), time(r, "ended_at"), r.getString("latest"),
                r.getObject("user_id", UUID.class), r.getObject("lab_id", UUID.class), r.getObject("lab_version_id", UUID.class),
                r.getString("environment_id"), r.getLong("revision"), time(r, "expires_at"), r.getString("failure_code"),
                r.getString("reset_failure_code"), r.getObject("reset_command_id", UUID.class));
    }

    private JdbcClient.StatementSpec learnerQuery(String sql, UUID user, Status status, String slug) {
        return jdbc.sql(sql).param("user", user).param("status", status == null ? null : status.name()).param("slug", slug);
    }

    private JdbcClient.StatementSpec adminQuery(String sql, Status status, UUID lab, UUID user) {
        return jdbc.sql(sql).param("user", user).param("status", status == null ? null : status.name()).param("lab", lab);
    }

    private static String stateFilter() { return "COALESCE(:status," + EFFECTIVE_STATUS + ")=" + EFFECTIVE_STATUS; }
    private static OffsetDateTime time(ResultSet r, String field) throws SQLException { return r.getObject(field, OffsetDateTime.class); }
    private static RuntimeException sessionMissing() { return missing("SESSION_NOT_FOUND", "Lab session was not found."); }
    private static <T> PageResponse<T> page(List<T> content, int page, int size, long total) {
        return new PageResponse<>(content, page, size, total, (int) Math.ceil((double) total / size));
    }
}
