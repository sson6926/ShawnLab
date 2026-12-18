package com.infralab.service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "labs.enabled", havingValue = "true")
class LabEnvironmentMessaging {
    private static final String EXCHANGE = "shawnlab.environment.commands";
    private final JdbcClient jdbc;
    private final RabbitTemplate rabbit;
    private final LearnerLabs labs;
    private final TransactionTemplate transactions;
    private final JsonMapper json = JsonMapper.builder().build();

    LabEnvironmentMessaging(JdbcClient jdbc, RabbitTemplate rabbit, LearnerLabs labs, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.rabbit = rabbit;
        this.labs = labs;
        this.transactions = transactions;
    }

    private record Command(UUID id, String type, String body) {}

    @Scheduled(fixedDelay = 1000)
    void publish() {
        transactions.executeWithoutResult(transaction -> {
            var pending = jdbc.sql("""
                    SELECT c.command_id,c.routing_key,c.body::text
                    FROM lab_environment_commands c WHERE c.published_at IS NULL AND NOT EXISTS (
                        SELECT 1 FROM lab_environment_commands p
                        WHERE p.session_id=c.session_id AND p.published_at IS NULL
                          AND (p.created_at,p.command_id)<(c.created_at,c.command_id)
                    )
                    ORDER BY c.created_at,c.command_id LIMIT 1 FOR UPDATE OF c SKIP LOCKED
                    """).query((rs, n) -> new Command(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                    .optional();
            if (pending.isEmpty()) return;
            var command = pending.get();
            var properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId(command.id().toString());
            properties.setType(command.type());
            var correlation = new CorrelationData(command.id().toString());
            rabbit.send(EXCHANGE, command.type(), new Message(command.body().getBytes(StandardCharsets.UTF_8), properties),
                    correlation);
            try {
                var confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
                if (!confirm.ack() || correlation.getReturned() != null) {
                    throw new IllegalStateException("Environment command was not routed: " + command.id());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Command publisher was interrupted", ex);
            } catch (ExecutionException | TimeoutException ex) {
                throw new IllegalStateException("No broker confirmation for command " + command.id(), ex);
            }
            jdbc.sql("UPDATE lab_environment_commands SET published_at=clock_timestamp() WHERE command_id=:id")
                    .param("id", command.id()).update();
        });
    }

    @RabbitListener(queues = "shawnlab.business.environment.lifecycle")
    void lifecycle(Message message) {
        Lifecycle event;
        try {
            var payload = json.readTree(message.getBody());
            if (payload.path("eventVersion").asInt() != 1) return;
            var data = payload.path("data");
            String type = payload.path("eventType").asText("");
            String environment = payload.path("environmentId").asText("");
            if (environment.isEmpty()) return;
            var command = data.path("commandId").asText("");
            var deadline = data.path("expiresAt").asText("");
            event = new Lifecycle(type, environment, data.path("status").asText(""), data.path("reason").asText(null),
                    payload.path("generation").asLong(), payload.path("revision").asLong(),
                    deadline.isEmpty() ? null : OffsetDateTime.parse(deadline), command);
        } catch (RuntimeException ex) {
            throw new AmqpRejectAndDontRequeueException("Invalid lifecycle event", ex);
        }
        if ("environment.command.rejected".equals(event.type())) {
            UUID command;
            try {
                command = UUID.fromString(event.command());
            } catch (IllegalArgumentException ex) {
                return;
            }
            labs.rejectReset(event.environment(), command, event.reason() == null ? "COMMAND_REJECTED" : event.reason());
        } else if (!event.status().isEmpty() && event.revision() > 0) {
            labs.project(event.environment(), event.status(), event.generation(), event.revision(), event.expires(), event.reason());
        }
    }

    private record Lifecycle(String type, String environment, String status, String reason, long generation, long revision,
            OffsetDateTime expires, String command) {}
}
