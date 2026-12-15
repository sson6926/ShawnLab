package com.infralab.controller;

import com.infralab.dto.LabCreatedResponse;
import com.infralab.dto.LabRequests;
import com.infralab.security.SessionPrincipal;
import com.infralab.service.LabService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/labs")
@RequiredArgsConstructor
public class AdminLabController {
    private final LabService labs;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public LabCreatedResponse create(@AuthenticationPrincipal SessionPrincipal principal,
            @Valid @RequestBody LabRequests.Create request) {
        return labs.create(request, principal.userId());
    }
}
