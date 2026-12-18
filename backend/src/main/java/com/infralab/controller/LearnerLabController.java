package com.infralab.controller;

import com.infralab.security.SessionPrincipal;
import com.infralab.dto.PageResponse;
import com.infralab.service.LabSessionHistory;
import com.infralab.service.LearnerLabs;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class LearnerLabController {
    private final LearnerLabs labs;
    private final LabSessionHistory history;

    public LearnerLabController(LearnerLabs labs, LabSessionHistory history) {
        this.labs = labs;
        this.history = history;
    }

    @GetMapping("/labs")
    List<LearnerLabs.Lab> catalog() {
        return labs.catalog();
    }

    @GetMapping("/labs/{slug}")
    LearnerLabs.Detail detail(@PathVariable String slug) {
        return labs.detail(slug);
    }

    @GetMapping("/lab-sessions/active")
    ResponseEntity<LearnerLabs.Session> active(@AuthenticationPrincipal SessionPrincipal principal) {
        var session = labs.active(principal.userId());
        return session == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(session);
    }

    @PostMapping("/labs/{slug}/sessions")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LearnerLabs.Session start(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String slug) {
        return labs.start(principal.userId(), slug);
    }

    @GetMapping("/lab-sessions/{sessionId}")
    LearnerLabs.Session session(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String sessionId) {
        return labs.get(principal.userId(), sessionId);
    }

    @DeleteMapping("/lab-sessions/{sessionId}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LearnerLabs.Session finish(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String sessionId) {
        return labs.finish(principal.userId(), sessionId);
    }

    @PostMapping("/lab-sessions/{sessionId}/submissions")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LearnerLabs.Submission submit(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String sessionId) {
        return labs.submit(principal.userId(), sessionId);
    }

    @GetMapping("/lab-sessions/{sessionId}/submissions/{id}")
    LabSessionHistory.SubmissionResult submission(@AuthenticationPrincipal SessionPrincipal principal,
            @PathVariable String sessionId, @PathVariable UUID id) {
        return history.submission(principal.userId(), sessionId, id);
    }

    @GetMapping("/lab-sessions/{sessionId}/submissions")
    PageResponse<LabSessionHistory.SubmissionResult> submissions(@AuthenticationPrincipal SessionPrincipal principal,
            @PathVariable String sessionId, @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return history.submissions(principal.userId(), sessionId, page, size);
    }

    @GetMapping("/lab-sessions/{sessionId}/lab")
    LabSessionHistory.SessionLab sessionLab(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String sessionId) {
        return history.sessionLab(principal.userId(), sessionId);
    }

    @GetMapping("/lab-sessions")
    PageResponse<LabSessionHistory.SessionHistoryItem> history(@AuthenticationPrincipal SessionPrincipal principal,
            @RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) LabSessionHistory.Status status, @RequestParam(required = false) String slug) {
        return history.learner(principal.userId(), page, size, status, slug);
    }

    record ResetRequest(@Positive long expectedGeneration) {}

    @PostMapping("/lab-sessions/{sessionId}/reset")
    @ResponseStatus(HttpStatus.ACCEPTED)
    LearnerLabs.Reset reset(@AuthenticationPrincipal SessionPrincipal principal, @PathVariable String sessionId,
            @Valid @RequestBody ResetRequest request) {
        return labs.reset(principal.userId(), sessionId, request.expectedGeneration());
    }
}
