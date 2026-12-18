package com.infralab.controller;

import com.infralab.dto.LabAuthoring.RuntimeProfiles;
import com.infralab.service.LabAuthoringService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class AdminLabProfileController {
    private final LabAuthoringService authoring;

    @GetMapping("/api/v1/admin/lab-runtime-profiles")
    public RuntimeProfiles runtimeProfiles() { return authoring.runtimeProfiles(); }
}
