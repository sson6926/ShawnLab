package com.infralab.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class AuthRequests {
    private AuthRequests() {}

    public record Register(
            @NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{1,50}") String username,
            @NotBlank @Email @Size(max = 255) String email,
            @NotBlank @Size(min = 8, max = 128) String password,
            @NotBlank @Size(max = 150) String displayName) {}

    public record Login(
            @NotBlank @Size(max = 50) String username,
            @NotBlank @Size(max = 128) String password) {}
}
