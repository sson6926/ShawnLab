package com.infralab.service;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "labs.enabled", havingValue = "true")
class LabResetReconciler {
    private static final Logger LOG = LoggerFactory.getLogger(LabResetReconciler.class);
    private final JdbcClient jdbc;
    private final TerminalAccessService terminal;
    private final LearnerLabs labs;

    LabResetReconciler(JdbcClient jdbc, TerminalAccessService terminal, LearnerLabs labs) {
        this.jdbc = jdbc;
        this.terminal = terminal;
        this.labs = labs;
    }

    @Scheduled(fixedDelay = 10000)
    void reconcile() {
        var pending = jdbc.sql("""
                SELECT s.id,s.environment_id,s.reset_command_id,c.published_at IS NOT NULL AS published,
                       s.reset_requested_at<clock_timestamp()-interval '120 seconds'
                       AND (s.reset_checked_at IS NULL OR s.reset_checked_at<s.reset_requested_at+interval '120 seconds') AS alert
                FROM lab_sessions s JOIN lab_environment_commands c ON c.command_id=s.reset_command_id
                WHERE s.reset_requested_at<clock_timestamp()-interval '30 seconds'
                ORDER BY s.reset_checked_at NULLS FIRST,s.reset_requested_at LIMIT 8
                """).query((r, n) -> new Pending(r.getString("id"), r.getString("environment_id"),
                        r.getObject("reset_command_id", UUID.class), r.getBoolean("published"), r.getBoolean("alert"))).list();
        for (Pending reset : pending) {
            jdbc.sql("UPDATE lab_sessions SET reset_checked_at=clock_timestamp() WHERE reset_command_id=:command")
                    .param("command", reset.command()).update();
            if (reset.alert()) LOG.warn("Lab reset pending over 120 seconds: sessionId={}, environmentId={}, commandId={}",
                    reset.session(), reset.environment(), reset.command());
            if (!reset.published()) continue;
            labs.refreshAdmin(reset.session());
            try {
                var outcome = terminal.commandOutcome(reset.environment(), reset.command());
                if ("REJECTED".equals(outcome.status())) labs.rejectReset(reset.environment(), reset.command(), outcome.reason());
            } catch (ResponseStatusException ignored) {
                // No authoritative result yet. Keep the pending request and check the next batch.
            }
        }
    }

    private record Pending(String session, String environment, UUID command, boolean published, boolean alert) {}
}
