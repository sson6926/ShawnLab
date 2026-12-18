package com.infralab.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.springframework.amqp.core.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest
class TerminalAccessIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired JdbcClient jdbc;
    @Autowired LearnerLabs labs;
    @TempDir Path temp;

    @Test
    void onlyOwnerCanIssueAndConsumeIsAtomicAcrossServiceInstances() throws Exception {
        var user = jdbc.sql("""
                INSERT INTO users(username,email,password_hash,display_name)
                VALUES ('terminal-owner','terminal-owner@example.test','test','Terminal Owner') RETURNING id
                """).query(UUID.class).single();
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var keyFile = temp.resolve("ticket.pem");
        Files.writeString(keyFile, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/environments/lab-env", exchange -> {
            byte[] response = "{\"sessionId\":\"lab-session\",\"status\":\"READY\",\"generation\":1}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var first = service(url, keyFile);
            var second = service(url, keyFile);
            first.bind("lab-session", user, "lab-env");
            assertThatThrownBy(() -> first.issue(UUID.randomUUID(), "lab-session", "workstation"))
                    .isInstanceOf(ResponseStatusException.class);

            String[] token = first.issue(user, "lab-session", "workstation").ticket().split("\\.");
            var signature = Signature.getInstance("Ed25519");
            signature.initVerify(keys.getPublic());
            signature.update((token[0] + "." + token[1]).getBytes(StandardCharsets.US_ASCII));
            assertThat(signature.verify(Base64.getUrlDecoder().decode(token[2]))).isTrue();
            var claims = JsonMapper.builder().build().readTree(Base64.getUrlDecoder().decode(token[1]));
            var access = new TerminalAccessService.Access(UUID.fromString(claims.path("jti").asString()), user,
                    "lab-session", "lab-env", 1, "workstation");
            var attemptOne = CompletableFuture.supplyAsync(() -> consume(first, access));
            var attemptTwo = CompletableFuture.supplyAsync(() -> consume(second, access));
            assertThat(attemptOne.join()).isNotEqualTo(attemptTwo.join());
            second.check(access, false);
            first.revoke("lab-session");
            assertThatThrownBy(() -> second.check(access, false)).isInstanceOf(ResponseStatusException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void correlatesResetRejectionsAndKeepsNewerEnvironmentGenerations() {
        UUID user = jdbc.sql("""
                INSERT INTO users(username,email,password_hash,display_name)
                VALUES ('reset-owner','reset-owner@example.test','test','Reset owner') RETURNING id
                """).query(UUID.class).single();
        UUID lab = jdbc.sql("""
                INSERT INTO labs(slug,title,difficulty,created_by) VALUES ('reset-case','Reset case','BEGINNER',:user) RETURNING id
                """).param("user", user).query(UUID.class).single();
        UUID version = jdbc.sql("""
                INSERT INTO lab_versions(lab_id,version_number,created_by) VALUES (:lab,1,:user) RETURNING id
                """).param("lab", lab).param("user", user).query(UUID.class).single();
        var expires = OffsetDateTime.now().plusMinutes(10).withNano(0);
        jdbc.sql("""
                INSERT INTO lab_sessions(id,user_id,environment_id,lab_version_id,status,generation,revision,expires_at)
                VALUES ('reset-session',:user,'reset-env',:version,'READY',1,3,:expiry)
                """).param("user", user).param("version", version).param("expiry", expires).update();
        UUID first = pendingReset();
        var listener = new LabEnvironmentMessaging(jdbc, null, labs, null);
        listener.lifecycle(rejection(UUID.randomUUID()));
        assertThat(labs.owned(user, "reset-session", false).resetCommand()).isEqualTo(first);
        listener.lifecycle(rejection(first));
        listener.lifecycle(rejection(first));
        assertThat(labs.owned(user, "reset-session", false).view().resetFailureCode()).isEqualTo("INVALID_STATE");
        UUID next = pendingReset();
        listener.lifecycle(rejection(first));
        assertThat(labs.owned(user, "reset-session", false).resetCommand()).isEqualTo(next);
        labs.project("reset-env", "READY", 2, 5, expires, null);
        labs.project("reset-env", "RESETTING", 1, 4, expires, null);
        var reset = labs.owned(user, "reset-session", false);
        assertThat(reset.view().generation()).isEqualTo(2);
        assertThat(reset.view().status()).isEqualTo("READY");
        assertThat(reset.resetCommand()).isNull();
    }

    private UUID pendingReset() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO lab_environment_commands(command_id,session_id,routing_key,body)
                VALUES (:id,'reset-session','environment.reset.requested','{}')
                """).param("id", id).update();
        jdbc.sql("""
                UPDATE lab_sessions SET reset_command_id=:id,reset_expected_generation=1,
                    reset_requested_at=clock_timestamp(),reset_failure_code=NULL WHERE id='reset-session'
                """).param("id", id).update();
        return id;
    }

    private Message rejection(UUID command) {
        return new Message("""
                {"eventVersion":1,"environmentId":"reset-env","eventType":"environment.command.rejected",
                 "data":{"commandId":"%s","reason":"INVALID_STATE"}}
                """.formatted(command).getBytes(StandardCharsets.UTF_8));
    }

    private TerminalAccessService service(String url, Path key) {
        return new TerminalAccessService(jdbc, url, "e".repeat(32), "t".repeat(32),
                key.toString(), "wss://terminal.example.test/ws/v1/terminal", false);
    }

    private boolean consume(TerminalAccessService service, TerminalAccessService.Access access) {
        try {
            service.check(access, true);
            return true;
        } catch (ResponseStatusException ex) {
            assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            return false;
        }
    }
}
