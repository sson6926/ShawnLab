package com.infralab.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

@Service
public class TerminalAccessService {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,127}");
    private static final Pattern NODE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,30}[a-z0-9])?");
    private static final String AUTHORIZED = """
            s.id = :session AND s.user_id = :subject AND s.environment_id = :environment
            AND s.revoked_at IS NULL AND s.reset_command_id IS NULL AND u.status = 'ACTIVE'
            AND (s.lab_version_id IS NULL OR (s.status='READY' AND s.generation=:generation))
            """;
    private final JdbcClient jdbc;
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String environmentUrl;
    private final String environmentToken;
    private final String gatewayToken;
    private final String keyPath;
    private final String websocketUrl;
    private final boolean allowLoopbackWs;

    TerminalAccessService(JdbcClient jdbc,
            @Value("${terminal.environment-url:}") String environmentUrl,
            @Value("${terminal.environment-token:}") String environmentToken,
            @Value("${terminal.gateway-token:}") String gatewayToken,
            @Value("${terminal.signing-key:}") String keyPath,
            @Value("${terminal.websocket-url:}") String websocketUrl,
            @Value("${terminal.allow-loopback-ws:false}") boolean allowLoopbackWs) {
        this.jdbc = jdbc;
        this.environmentUrl = environmentUrl;
        this.environmentToken = environmentToken;
        this.gatewayToken = gatewayToken;
        this.keyPath = keyPath;
        this.websocketUrl = websocketUrl;
        this.allowLoopbackWs = allowLoopbackWs;
    }

    public record Environment(String sessionId, String status, long generation, long revision, OffsetDateTime expiresAt) {}
    record TicketRow(UUID id, long issued, long expires) {}
    public record Ticket(String ticket, String websocketUrl, int expiresIn) {}
    public record Access(UUID jti, UUID sub, String sessionId, String environmentId, long generation, String node) {}
    record CommandOutcome(String status, String reason) {}

    public void bind(String session, UUID user, String environment) {
        validateID(session);
        validateID(environment);
        if (user == null) {
            throw status(HttpStatus.BAD_REQUEST);
        }
        if (!session.equals(environment(environment).sessionId())) {
            throw status(HttpStatus.CONFLICT);
        }
        int count = jdbc.sql("""
                INSERT INTO lab_sessions(id,user_id,environment_id)
                SELECT :session,id,:environment FROM users WHERE id=:subject AND status='ACTIVE'
                ON CONFLICT DO NOTHING
                """).param("session", session).param("subject", user).param("environment", environment).update();
        if (count != 1) {
            throw status(HttpStatus.CONFLICT);
        }
    }

    public void revoke(String session) {
        validateID(session);
        jdbc.sql("UPDATE lab_sessions SET revoked_at=statement_timestamp() WHERE id=:id AND revoked_at IS NULL")
                .param("id", session).update();
    }

    public Ticket issue(UUID user, String session, String node) {
        validateID(session);
        if (node == null || !NODE.matcher(node).matches()) {
            throw status(HttpStatus.BAD_REQUEST);
        }
        String environment = jdbc.sql("""
                SELECT s.environment_id FROM lab_sessions s JOIN users u ON u.id=s.user_id
                WHERE s.id=:session AND s.user_id=:subject AND s.revoked_at IS NULL
                    AND s.reset_command_id IS NULL AND u.status='ACTIVE'
                """).param("session", session).param("subject", user).query(String.class).optional()
                .orElseThrow(() -> status(HttpStatus.FORBIDDEN));
        if (keyPath.isBlank() || !validWebsocketUrl()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Terminal Gateway is not configured");
        }
        Environment snapshot = environment(environment);
        if (!session.equals(snapshot.sessionId()) || !"READY".equals(snapshot.status()) || snapshot.generation() < 1
                || (snapshot.expiresAt() != null && !snapshot.expiresAt().isAfter(OffsetDateTime.now()))) {
            throw status(HttpStatus.CONFLICT);
        }
        // An environment can live for at most 24 hours after entering READY.
        jdbc.sql("""
                DELETE FROM terminal_tickets WHERE id IN (
                    SELECT id FROM terminal_tickets WHERE expires_at < clock_timestamp() - INTERVAL '25 hours'
                    ORDER BY expires_at LIMIT 64
                )
                """).update();
        TicketRow row = jdbc.sql("""
                INSERT INTO terminal_tickets(session_id,user_id,environment_id,generation,node)
                SELECT s.id,s.user_id,s.environment_id,:generation,:node
                FROM lab_sessions s JOIN users u ON u.id=s.user_id WHERE
                """ + AUTHORIZED + """
                RETURNING id, extract(epoch FROM issued_at)::bigint, extract(epoch FROM expires_at)::bigint
                """).param("session", session).param("subject", user).param("environment", environment)
                .param("generation", snapshot.generation()).param("node", node)
                .query((rs, n) -> new TicketRow(rs.getObject(1, UUID.class), rs.getLong(2), rs.getLong(3)))
                .optional().orElseThrow(() -> status(HttpStatus.FORBIDDEN));
        String token = sign(Map.of("iss", "shawnlab-business", "aud", "terminal-gateway", "sub", user.toString(),
                "sessionId", session, "environmentId", environment, "generation", snapshot.generation(), "node", node,
                "jti", row.id().toString(), "iat", row.issued(), "exp", row.expires()));
        return new Ticket(token, websocketUrl, 30);
    }

    public void authorizeGateway(String authorization) {
        if (gatewayToken.length() < 32 || authorization == null || !MessageDigest.isEqual(
                ("Bearer " + gatewayToken).getBytes(StandardCharsets.UTF_8),
                authorization.getBytes(StandardCharsets.UTF_8))) {
            throw status(HttpStatus.UNAUTHORIZED);
        }
    }

    private boolean validWebsocketUrl() {
        try {
            URI endpoint = URI.create(websocketUrl);
            return endpoint.getHost() != null && endpoint.getUserInfo() == null
                    && ("wss".equals(endpoint.getScheme()) || (allowLoopbackWs && "ws".equals(endpoint.getScheme())
                    && "127.0.0.1".equals(endpoint.getHost())));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    public void check(Access a, boolean consume) {
        validateID(a.sessionId());
        validateID(a.environmentId());
        if (a.sub() == null || a.jti() == null || a.generation() < 1 || a.node() == null || !NODE.matcher(a.node()).matches()) {
            throw status(HttpStatus.BAD_REQUEST);
        }
        String binding = """
                t.id=:ticket AND t.session_id=s.id AND t.user_id=s.user_id AND t.environment_id=s.environment_id
                AND t.generation=:generation AND t.node=:node AND
                """;
        String sql = consume
                ? "UPDATE terminal_tickets t SET consumed_at=statement_timestamp() FROM lab_sessions s JOIN users u ON u.id=s.user_id WHERE t.consumed_at IS NULL AND t.expires_at>clock_timestamp() AND " + binding + AUTHORIZED
                : "SELECT EXISTS(SELECT 1 FROM terminal_tickets t CROSS JOIN lab_sessions s JOIN users u ON u.id=s.user_id WHERE t.consumed_at IS NOT NULL AND " + binding + AUTHORIZED + ")";
        var statement = jdbc.sql(sql).param("ticket", a.jti()).param("subject", a.sub())
                .param("session", a.sessionId()).param("environment", a.environmentId())
                .param("generation", a.generation()).param("node", a.node());
        if (consume ? statement.update() != 1 : !statement.query(Boolean.class).single()) {
            throw status(HttpStatus.FORBIDDEN);
        }
    }

    Environment environment(String id) {
        validateID(id);
        var value = environmentGet("/internal/v1/environments/" + id);
        var expires = value.path("expiresAt").asText("");
        return new Environment(value.path("sessionId").asText(), value.path("status").asText(),
                value.path("generation").asLong(), value.path("revision").asLong(),
                expires.isEmpty() ? null : OffsetDateTime.parse(expires));
    }

    CommandOutcome commandOutcome(String environment, UUID command) {
        validateID(environment);
        var value = environmentGet("/internal/v1/environments/" + environment + "/commands/" + command);
        return new CommandOutcome(value.path("outcome").asText(), value.path("reason").asText("COMMAND_REJECTED"));
    }

    private JsonNode environmentGet(String path) {
        if (environmentUrl.isBlank() || environmentToken.length() < 32) {
            throw status(HttpStatus.SERVICE_UNAVAILABLE);
        }
        var request = HttpRequest.newBuilder(URI.create(environmentUrl.replaceAll("/+$", "") + path)).timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer " + environmentToken).GET().build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                throw status(HttpStatus.NOT_FOUND);
            }
            if (response.statusCode() != 200) {
                throw status(HttpStatus.SERVICE_UNAVAILABLE);
            }
            return json.readTree(response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw status(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (java.io.IOException ex) {
            throw status(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private String sign(Map<String, Object> claims) {
        try {
            String pem = Files.readString(Path.of(keyPath)).replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
            var key = KeyFactory.getInstance("Ed25519").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
            var base64 = Base64.getUrlEncoder().withoutPadding();
            String input = base64.encodeToString("{\"alg\":\"EdDSA\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                    + "." + base64.encodeToString(json.writeValueAsBytes(claims));
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + base64.encodeToString(signature.sign());
        } catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException ex) {
            throw status(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private static void validateID(String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw status(HttpStatus.BAD_REQUEST);
        }
    }

    private static ResponseStatusException status(HttpStatus code) {
        return new ResponseStatusException(code);
    }
}
