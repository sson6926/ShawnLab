package com.infralab.controller;

import com.infralab.dto.PageResponse;
import com.infralab.security.SessionPrincipal;
import com.infralab.service.LabSessionHistory;
import com.infralab.service.LearnerLabs;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/lab-sessions")
@RequiredArgsConstructor
public class AdminLabSessionController {
    private final LabSessionHistory history;
    private final LearnerLabs labs;

    @GetMapping("/metrics")
    LabSessionHistory.Operations metrics() { return history.operations(); }

    @GetMapping
    PageResponse<LabSessionHistory.AdminSession> list(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) LabSessionHistory.Status status, @RequestParam(required = false) UUID labId,
            @RequestParam(required = false) UUID userId) {
        return history.admin(page, size, status, labId, userId);
    }

    @GetMapping("/{sessionId}")
    LabSessionHistory.AdminSession detail(@PathVariable String sessionId) { return history.adminDetail(sessionId); }

    @DeleteMapping("/{sessionId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LabSessionHistory.AdminSession terminate(@PathVariable String sessionId, @AuthenticationPrincipal SessionPrincipal principal,
            @RequestHeader(name = "X-Request-Id", required = false) String requestId) {
        labs.finishAdmin(principal.userId(), sessionId, requestId);
        return history.adminDetail(sessionId);
    }
}
