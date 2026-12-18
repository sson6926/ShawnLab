package com.infralab.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "labs.enabled", havingValue = "true")
class LabValidationWorker {
    private record Job(UUID id, String session, String environment, long generation, UUID version) {}
    private record Check(String stepKey, String name, String type, JsonNode config, String failureMessage) {}
    private record Result(String status, String failureCode, List<LabSessionHistory.CheckResult> checks) {}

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
                UPDATE lab_submissions a SET attempt_id=:attempt,lease_until=clock_timestamp()+INTERVAL '60 seconds'
                FROM pending,lab_sessions s WHERE a.id=pending.id AND s.id=a.session_id
                RETURNING a.id,s.id,s.environment_id,a.generation,s.lab_version_id
                """).param("attempt", attempt).query((rs, n) -> new Job(rs.getObject(1, UUID.class),
                        rs.getString(2), rs.getString(3), rs.getLong(4), rs.getObject(5, UUID.class))).optional();
        if (job.isEmpty()) return;
        var task = job.get();
        Result result = validate(task);
        jdbc.sql("""
                WITH current_session AS (
                    SELECT s.id,s.status='READY' AND s.revoked_at IS NULL AND s.reset_command_id IS NULL
                        AND s.generation=:generation AND s.expires_at>clock_timestamp() AND u.status='ACTIVE' AS valid
                    FROM lab_sessions s JOIN users u ON s.user_id=u.id WHERE s.id=:session FOR UPDATE OF s
                )
                UPDATE lab_submissions a SET status=CASE WHEN s.valid THEN :result ELSE 'ERROR' END,
                    failure_code=CASE WHEN s.valid THEN :failure ELSE 'ENVIRONMENT_CHANGED' END,
                    checks=CASE WHEN s.valid THEN CAST(:checks AS jsonb) ELSE '[]'::jsonb END,
                    completed_at=clock_timestamp(),lease_until=NULL
                FROM current_session s
                WHERE a.id=:id AND a.status='PENDING' AND a.attempt_id=:attempt AND s.id=a.session_id
                    AND a.lease_until>clock_timestamp()
                """).param("result", result.status()).param("failure", result.failureCode())
                .param("checks", json.writeValueAsString(result.checks())).param("generation", task.generation())
                .param("session", task.session()).param("id", task.id()).param("attempt", attempt).update();
    }

    private Result validate(Job task) {
        if (gateway.isBlank() || token.length() < 32) return new Result("ERROR", "CHECKER_UNAVAILABLE", List.of());
        var checks = jdbc.sql("""
                SELECT st.step_key,c.name,c.checker_type,c.configuration,c.failure_message
                FROM lab_steps st JOIN lab_checks c ON c.lab_step_id=st.id
                WHERE st.lab_version_id=:version ORDER BY st.position,c.position LIMIT 11
                """).param("version", task.version()).query((r, n) -> new Check(r.getString("step_key"), r.getString("name"),
                        r.getString("checker_type"), json.readTree(r.getString("configuration")), r.getString("failure_message"))).list();
        if (checks.isEmpty() || checks.size() > 10) return new Result("ERROR", "CHECKER_UNAVAILABLE", List.of());
        var results = new ArrayList<LabSessionHistory.CheckResult>();
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        String failure = null;
        try {
            if (!ready(task)) return new Result("ERROR", "ENVIRONMENT_CHANGED", List.of());
            for (Check check : checks) {
                String status;
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    status = "ERROR";
                    failure = "CHECKER_TIMEOUT";
                } else {
                    try {
                        status = run(task, check, remaining) ? "PASSED" : "FAILED";
                    } catch (IOException | IllegalArgumentException ex) {
                        status = "ERROR";
                        failure = "CHECKER_UNAVAILABLE";
                    }
                }
                String message = switch (status) {
                    case "FAILED" -> check.failureMessage() == null ? "The check did not pass." : check.failureMessage();
                    case "ERROR" -> "The check could not run.";
                    default -> null;
                };
                results.add(new LabSessionHistory.CheckResult(check.stepKey(), check.name(), status, message));
            }
            if (!ready(task)) return new Result("ERROR", "ENVIRONMENT_CHANGED", List.of());
        } catch (ResponseStatusException ex) {
            return new Result("ERROR", "ENVIRONMENT_CHANGED", List.of());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return new Result("ERROR", "CHECKER_INTERRUPTED", List.of());
        }
        if (failure != null) return new Result("ERROR", failure, results);
        return new Result(results.stream().anyMatch(result -> "FAILED".equals(result.status())) ? "FAILED" : "PASSED", null, results);
    }

    private boolean run(Job task, Check check, long remaining) throws IOException, InterruptedException {
        var payload = new LinkedHashMap<String, Object>(Map.of("sessionId", task.session(), "environmentId", task.environment(),
                "generation", task.generation()));
        String path;
        if (LabRuntimeProfiles.LEGACY.equals(check.type())) {
            path = "answer-file";
        } else if (LabRuntimeProfiles.FILE_EQUALS.equals(check.type())) {
            path = "file-text-equals";
            for (String key : List.of("workspace", "node", "relativePath", "expectedText")) {
                if (!check.config().path(key).isString()) throw new IllegalArgumentException("Invalid stored check configuration");
                payload.put(key, check.config().path(key).asText());
            }
        } else throw new IllegalArgumentException("Unknown checker type");
        var request = HttpRequest.newBuilder(URI.create(gateway + "/internal/v1/validation/" + path))
                .timeout(Duration.ofNanos(Math.min(remaining, Duration.ofSeconds(9).toNanos())))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("Validation returned " + response.statusCode());
        try {
            var passed = json.readTree(response.body()).path("passed");
            if (passed.isBoolean()) return passed.asBoolean();
        } catch (RuntimeException ex) {
            throw new IOException("Invalid validation response", ex);
        }
        throw new IOException("Missing validation status");
    }

    private boolean ready(Job task) {
        var snapshot = terminal.environment(task.environment());
        return task.session().equals(snapshot.sessionId()) && task.generation() == snapshot.generation()
                && "READY".equals(snapshot.status()) && snapshot.expiresAt() != null
                && snapshot.expiresAt().isAfter(OffsetDateTime.now());
    }
}
