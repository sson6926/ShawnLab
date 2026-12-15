package com.infralab.controller;

import com.infralab.security.SessionPrincipal;
import com.infralab.service.TerminalAccessService;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TerminalAccessController {
    private final TerminalAccessService terminal;

    public TerminalAccessController(TerminalAccessService terminal) {
        this.terminal = terminal;
    }

    record RequestedNode(String node) {}
    record SessionBinding(UUID userId, String environmentId) {}

    @PostMapping("/api/v1/lab-sessions/{sessionId}/terminal-tickets")
    ResponseEntity<TerminalAccessService.Ticket> issue(@AuthenticationPrincipal SessionPrincipal principal,
            @PathVariable String sessionId, @RequestBody RequestedNode request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(terminal.issue(principal.userId(), sessionId, request.node()));
    }

    @PutMapping("/api/v1/admin/lab-sessions/{sessionId}/terminal-access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void bind(@PathVariable String sessionId, @RequestBody SessionBinding request) {
        terminal.bind(sessionId, request.userId(), request.environmentId());
    }

    @DeleteMapping("/api/v1/admin/lab-sessions/{sessionId}/terminal-access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@PathVariable String sessionId) {
        terminal.revoke(sessionId);
    }

    @PostMapping("/internal/v1/terminal/consume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void consume(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody TerminalAccessService.Access access) {
        terminal.authorizeGateway(authorization);
        terminal.check(access, true);
    }

    @PostMapping("/internal/v1/terminal/access")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void access(@RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody TerminalAccessService.Access access) {
        terminal.authorizeGateway(authorization);
        terminal.check(access, false);
    }
}
