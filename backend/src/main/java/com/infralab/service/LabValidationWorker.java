package com.infralab.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "labs.enabled", havingValue = "true")
class LabValidationWorker {
    private record Job(UUID id, String session, String environment, long generation, boolean supported) {}

    private final JdbcClient jdbc;
    private final TerminalAccessService terminal;
    private final String gateway;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final JsonMapper json = JsonMapper.builder().build();

    LabValidationWorker(JdbcClient jdbc, TerminalAccessService terminal, @Value("${labs.gateway-url}") String gateway,
            @Value("${labs.validation-token}") String token) {
        this.jdbc = jdbc;
        this.terminal = terminal;
        this.gateway = gateway.replaceAll("/+$", "");
        this.token = token;
    }

    @Scheduled(fixedDelay = 1000)
    void grade() {
        UUID attempt = UUID.randomUUID();
        var job = jdbc.sql("""
                WITH pending AS (
                    SELECT id FROM lab_submissions WHERE status='PENDING'
                      AND (lease_until IS NULL OR lease_until<clock_timestamp())
                    ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE lab_submissions a SET attempt_id=:attempt,lease_until=clock_timestamp()+INTERVAL '30 seconds'
                FROM pending,lab_sessions s WHERE a.id=pending.id AND s.id=a.session_id
                RETURNING a.id,s.id,s.environment_id,a.generation, EXISTS (
                    SELECT 1 FROM lab_steps st JOIN lab_checks c ON c.lab_step_id=st.id
                    WHERE st.lab_version_id=s.lab_version_id AND c.checker_type='MVP_ANSWER_FILE'
                )
                """).param("attempt", attempt).query((rs, n) -> new Job(rs.getObject(1, UUID.class),
                        rs.getString(2), rs.getString(3), rs.getLong(4), rs.getBoolean(5))).optional();
        if (job.isEmpty()) return;
        var task = job.get();
        String result = validate(task);
        jdbc.sql("""
                UPDATE lab_submissions a SET status=CASE WHEN s.status='READY' AND s.revoked_at IS NULL
                    AND s.generation=a.generation AND s.expires_at>clock_timestamp() AND u.status='ACTIVE'
                    THEN :result ELSE 'ERROR' END,lease_until=NULL
                FROM lab_sessions s JOIN users u ON s.user_id=u.id
                WHERE a.id=:id AND a.status='PENDING' AND a.attempt_id=:attempt AND s.id=a.session_id
                """).param("result", result).param("id", task.id()).param("attempt", attempt).update();
    }

    private String validate(Job task) {
        if (!task.supported() || gateway.isBlank() || token.length() < 32) return "ERROR";
        try {
            if (!ready(task)) return "ERROR";
            var body = json.writeValueAsString(Map.of("sessionId", task.session(), "environmentId", task.environment(),
                    "generation", task.generation()));
            var request = HttpRequest.newBuilder(URI.create(gateway + "/internal/v1/validation/answer-file"))
                    .timeout(Duration.ofSeconds(9)).header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || !ready(task)) return "ERROR";
            var passed = json.readTree(response.body()).path("passed");
            return passed.isBoolean() ? (passed.asBoolean() ? "PASSED" : "FAILED") : "ERROR";
        } catch (IOException | ResponseStatusException | IllegalArgumentException ex) {
            return "ERROR";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return "ERROR";
        }
    }

    private boolean ready(Job task) {
        var snapshot = terminal.environment(task.environment());
        return task.session().equals(snapshot.sessionId()) && task.generation() == snapshot.generation()
                && "READY".equals(snapshot.status()) && snapshot.expiresAt() != null
                && snapshot.expiresAt().isAfter(OffsetDateTime.now());
    }
}
