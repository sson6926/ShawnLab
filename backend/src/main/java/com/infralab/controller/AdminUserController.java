package com.infralab.controller;

import com.infralab.dto.PageResponse;
import com.infralab.dto.UserRequests;
import com.infralab.dto.UserResponse;
import com.infralab.service.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/users")
@RequiredArgsConstructor
public class AdminUserController {
    private final UserService users;

    @GetMapping
    public PageResponse<UserResponse> list(@RequestParam(defaultValue = "0") @Min(0) @Max(1000000) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return users.list(page, size);
    }

    @GetMapping("/{id}")
    public UserResponse get(@PathVariable UUID id) {
        return users.get(id);
    }

    @PatchMapping("/{id}/status")
    public UserResponse changeStatus(@PathVariable UUID id, @Valid @RequestBody UserRequests.Status status) {
        return users.changeStatus(id, status.status());
    }

    @PutMapping("/{id}/roles")
    public UserResponse replaceRoles(@PathVariable UUID id, @Valid @RequestBody UserRequests.Roles roles) {
        return users.replaceRoles(id, roles.roles());
    }
}
