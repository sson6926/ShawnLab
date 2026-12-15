package com.infralab.dto;

import com.infralab.enums.UserStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;

public record UserResponse(
        UUID id,
        String username,
        String email,
        String displayName,
        String avatarUrl,
        UserStatus status,
        boolean emailVerified,
        Instant lastLoginAt,
        Instant createdAt,
        Instant updatedAt,
        List<String> roles) {

    public record Listing(List<UserResponse> content, int page, int size, long totalElements, int totalPages) {
        public Listing(Page<UserResponse> users) {
            this(users.getContent(), users.getNumber(), users.getSize(), users.getTotalElements(),
                    users.getTotalPages());
        }
    }
}
