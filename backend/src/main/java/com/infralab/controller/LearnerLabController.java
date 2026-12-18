package com.infralab.controller;

import com.infralab.security.SessionPrincipal;
import com.infralab.service.LearnerLabs;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class LearnerLabController {
    private final LearnerLabs labs;

    public LearnerLabController(LearnerLabs labs) {
        this.labs = labs;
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
    LearnerLabs.Submission submission(@AuthenticationPrincipal SessionPrincipal principal,
            @PathVariable String sessionId, @PathVariable UUID id) {
        return labs.submission(principal.userId(), sessionId, id);
    }
}
