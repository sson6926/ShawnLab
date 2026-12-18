package com.infralab.controller;

import com.infralab.dto.LabCreatedResponse;
import com.infralab.dto.LabAuthoring.*;
import com.infralab.dto.LabRequests;
import com.infralab.dto.PageResponse;
import com.infralab.enums.LabDifficulty;
import com.infralab.enums.LabStatus;
import com.infralab.security.SessionPrincipal;
import com.infralab.service.LabAuthoringService;
import com.infralab.service.LabService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/admin/labs")
@RequiredArgsConstructor
public class AdminLabController {
    private final LabService labs;
    private final LabAuthoringService authoring;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public LabCreatedResponse create(@AuthenticationPrincipal SessionPrincipal principal,
            @Valid @RequestBody LabRequests.Create request) {
        return labs.create(request, principal.userId());
    }

    @GetMapping
    public PageResponse<AdminLab> list(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) String q, @RequestParam(required = false) LabStatus status,
            @RequestParam(required = false) LabDifficulty difficulty) {
        return authoring.list(page, size, q, status, difficulty);
    }

    @GetMapping("/{labId}")
    public AdminLab detail(@PathVariable UUID labId) { return authoring.detail(labId); }

    @PatchMapping("/{labId}")
    public AdminLab update(@PathVariable UUID labId, @RequestBody JsonNode patch) { return authoring.update(labId, patch); }

    @GetMapping("/{labId}/versions")
    public PageResponse<VersionSummary> versions(@PathVariable UUID labId,
            @RequestParam(defaultValue = "0") @Min(0) int page, @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return authoring.versions(labId, page, size);
    }

    @GetMapping("/{labId}/versions/{versionId}")
    public ResponseEntity<VersionDetail> version(@PathVariable UUID labId, @PathVariable UUID versionId) {
        return respond(authoring.version(labId, versionId));
    }

    @PostMapping("/{labId}/versions")
    public ResponseEntity<VersionDetail> cloneVersion(@PathVariable UUID labId,
            @AuthenticationPrincipal SessionPrincipal principal, @Valid @RequestBody CloneVersion request) {
        var created = authoring.cloneVersion(labId, request.sourceVersionId(), principal.userId());
        return ResponseEntity.created(URI.create("/api/v1/admin/labs/" + labId + "/versions/" + created.detail().id()))
                .eTag(Long.toString(created.revision())).body(created.detail());
    }

    @PutMapping("/{labId}/versions/{versionId}")
    public ResponseEntity<VersionDetail> save(@PathVariable UUID labId, @PathVariable UUID versionId,
            @RequestHeader(name = "If-Match", required = false) String match, @RequestBody DraftContent content) {
        return respond(authoring.save(labId, versionId, match, content));
    }

    @PostMapping("/{labId}/versions/{versionId}/publish")
    public ResponseEntity<VersionDetail> publish(@PathVariable UUID labId, @PathVariable UUID versionId,
            @RequestHeader(name = "If-Match", required = false) String match,
            @RequestHeader(name = "X-Request-Id", required = false) String requestId,
            @AuthenticationPrincipal SessionPrincipal principal) {
        return respond(authoring.publish(labId, versionId, match, principal.userId(), requestId));
    }

    @PostMapping("/{labId}/archive")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void archive(@PathVariable UUID labId, @AuthenticationPrincipal SessionPrincipal principal,
            @RequestHeader(name = "X-Request-Id", required = false) String requestId) {
        authoring.archive(labId, principal.userId(), requestId);
    }

    private ResponseEntity<VersionDetail> respond(VersionRead version) {
        return ResponseEntity.ok().eTag(Long.toString(version.revision())).body(version.detail());
    }
}
