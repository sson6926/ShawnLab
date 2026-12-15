package com.infralab.lab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class LabCreationIT {
    private static final String LABS = "/api/v1/admin/labs";
    private static final String PASSWORD = "test-lab-account";

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    @Test
    void createsLabAndInitialDraftAndRejectsDuplicateSlug() throws Exception {
        var admin = signIn(true);
        var request = labRequest("linux-basics");
        var response = admin.post(LABS, request);
        assertThat(response.statusCode()).isEqualTo(201);
        var body = json.readTree(response.body());
        UUID labId = UUID.fromString(body.required("labId").asString());
        UUID versionId = UUID.fromString(body.required("versionId").asString());

        assertThat(jdbc.sql("""
                SELECT count(*) FROM labs l JOIN lab_versions v ON v.lab_id = l.id
                WHERE l.id = :labId AND v.id = :versionId
                  AND l.slug = 'linux-basics' AND l.title = 'Linux Basics'
                  AND l.status = 'DRAFT' AND l.difficulty = 'BEGINNER'
                  AND l.created_by = :author AND v.created_by = :author
                  AND v.version_number = 1 AND v.status = 'DRAFT'
                  AND v.environment_spec IS NULL AND v.published_at IS NULL
                """).param("labId", labId).param("versionId", versionId).param("author", admin.userId)
                .query(Integer.class).single()).isEqualTo(1);

        var duplicate = admin.post(LABS, request);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(json.readTree(duplicate.body()).required("code").asString()).isEqualTo("LAB_SLUG_EXISTS");

        assertThatThrownBy(() -> insertVersion(labId, admin.userId, 2, "DRAFT"))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_lab_draft_version");
        insertVersion(labId, admin.userId, 2, "PUBLISHED");
        assertThatThrownBy(() -> insertVersion(labId, admin.userId, 3, "PUBLISHED"))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_lab_published_version");
    }

    @Test
    void storesJsonSpecificationsAndEnforcesStepAndCheckPositions() throws Exception {
        var admin = signIn(true);
        var response = admin.post(LABS, labRequest("lab-schema"));
        assertThat(response.statusCode()).isEqualTo(201);
        UUID versionId = UUID.fromString(json.readTree(response.body()).required("versionId").asString());
        jdbc.sql("""
                UPDATE lab_versions SET environment_spec = '{"schemaVersion":1,"runtime":"CONTAINER"}'::jsonb
                WHERE id = :id
                """).param("id", versionId).update();
        assertThat(jdbc.sql("SELECT environment_spec ->> 'runtime' FROM lab_versions WHERE id = :id")
                .param("id", versionId).query(String.class).single()).isEqualTo("CONTAINER");

        UUID firstStep = insertStep(versionId, "first", 1);
        UUID secondStep = insertStep(versionId, "second", 2);
        assertThatThrownBy(() -> insertStep(versionId, "duplicate-position", 2))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_lab_steps_position");
        assertThatThrownBy(() -> insertStep(versionId, "first", 3))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_lab_steps_key");

        jdbc.sql("UPDATE lab_steps SET position = 3 - position WHERE lab_version_id = :id")
                .param("id", versionId).update();
        assertThat(jdbc.sql("SELECT id FROM lab_steps WHERE lab_version_id = :id ORDER BY position")
                .param("id", versionId).query(UUID.class).list()).containsExactly(secondStep, firstStep);

        var insertCheck = """
                INSERT INTO lab_checks (lab_step_id, name, checker_type, configuration, weight, timeout_ms, position)
                VALUES (:step, 'Verify result', 'EXEC', '{"target":"workstation"}'::jsonb, 100, 1000, 1)
                """;
        jdbc.sql(insertCheck).param("step", firstStep).update();
        assertThatThrownBy(() -> jdbc.sql(insertCheck).param("step", firstStep).update())
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("uq_lab_checks_position");
    }

    @Test
    void onlyAdminsCanCreateLabsWithValidMetadata() throws Exception {
        var anonymous = new Session();
        anonymous.refreshCsrf();
        assertThat(anonymous.post(LABS, labRequest("anonymous-lab")).statusCode()).isEqualTo(401);

        var member = signIn(false);
        assertThat(member.post(LABS, labRequest("member-lab")).statusCode()).isEqualTo(403);

        var admin = signIn(true);
        assertThat(admin.post(LABS, labRequest("Invalid Slug")).statusCode()).isEqualTo(400);
    }

    @Test
    void rollsBackLabWhenInitialDraftInsertFails() throws Exception {
        var admin = signIn(true);
        jdbc.sql("""
                ALTER TABLE lab_versions ADD CONSTRAINT test_reject_draft_author
                CHECK (created_by <> '%s'::uuid) NOT VALID
                """.formatted(admin.userId)).update();
        try {
            assertThat(admin.post(LABS, labRequest("rolled-back-lab")).statusCode()).isEqualTo(500);
            assertThat(jdbc.sql("SELECT count(*) FROM labs WHERE slug = 'rolled-back-lab'")
                    .query(Integer.class).single()).isZero();
        } finally {
            jdbc.sql("ALTER TABLE lab_versions DROP CONSTRAINT test_reject_draft_author").update();
        }
    }

    private void insertVersion(UUID lab, UUID author, int number, String status) {
        jdbc.sql("""
                INSERT INTO lab_versions (lab_id, created_by, version_number, status)
                VALUES (:lab, :author, :number, :status)
                """).param("lab", lab).param("author", author).param("number", number).param("status", status).update();
    }

    private UUID insertStep(UUID version, String key, int position) {
        return jdbc.sql("""
                INSERT INTO lab_steps (lab_version_id, step_key, title, instruction, position, max_score)
                VALUES (:version, :key, 'Step', 'Read the instructions', :position, 10)
                RETURNING id
                """).param("version", version).param("key", key).param("position", position)
                .query(UUID.class).single();
    }

    private Map<String, String> labRequest(String slug) {
        return Map.of("title", "Linux Basics", "slug", slug, "difficulty", "BEGINNER");
    }

    private Session signIn(boolean admin) throws Exception {
        var session = new Session();
        String username = "lab-" + UUID.randomUUID();
        session.refreshCsrf();
        var registered = session.post("/api/v1/auth/register", Map.of("username", username,
                "email", username + "@example.test", "password", PASSWORD, "displayName", "Lab Tester"));
        assertThat(registered.statusCode()).isEqualTo(201);
        session.userId = UUID.fromString(json.readTree(registered.body()).required("id").asString());
        if (admin) {
            jdbc.sql("INSERT INTO user_roles (user_id, role_id) SELECT :id, id FROM roles WHERE name = 'ADMIN'")
                    .param("id", session.userId).update();
        }
        assertThat(session.post("/api/v1/auth/login", Map.of("username", username, "password", PASSWORD))
                .statusCode()).isEqualTo(200);
        session.refreshCsrf();
        return session;
    }

    private class Session {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .build();
        private UUID userId;
        private String csrfHeader;
        private String csrfToken;

        void refreshCsrf() throws Exception {
            var response = http.send(request("/api/v1/auth/csrf").GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            var body = json.readTree(response.body());
            csrfHeader = body.required("headerName").asString();
            csrfToken = body.required("token").asString();
        }

        HttpResponse<String> post(String path, Map<String, String> body) throws Exception {
            return http.send(request(path).header(csrfHeader, csrfToken).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(Duration.ofSeconds(15)).header("Accept", "application/json, application/problem+json");
        }
    }
}
