package com.infralab.mapper;

import com.infralab.dto.UserResponse;
import com.infralab.entity.User;

public final class UserMapper {
    private UserMapper() {}

    public static UserResponse toResponse(User user) {
        return new UserResponse(user.getId(), user.getUsername(), user.getEmail(), user.getDisplayName(),
                user.getAvatarUrl(), user.getStatus(), user.isEmailVerified(), user.getLastLoginAt(),
                user.getCreatedAt(), user.getUpdatedAt(), user.getRoleNames().stream().sorted().toList());
    }
}
