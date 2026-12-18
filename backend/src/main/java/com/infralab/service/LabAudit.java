package com.infralab.service;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class LabAudit {
    private final JdbcClient jdbc;

    LabAudit(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void record(UUID actor, String action, String target, String requestId) {
        jdbc.sql("""
                INSERT INTO lab_admin_audit(actor_user_id,action,target_id,request_id)
                VALUES (:actor,:action,:target,:request)
                """).param("actor", actor).param("action", action).param("target", target)
                .param("request", requestId == null || requestId.length() > 128 ? null : requestId).update();
    }
}
