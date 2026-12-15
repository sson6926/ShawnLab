package com.infralab.dto;

import com.infralab.enums.UserStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;

public final class UserRequests {
    private UserRequests() {}

    public static class Profile {
        @Size(max = 150)
        @Pattern(regexp = "(?s).*\\S.*")
        @Getter
        @Setter
        private String displayName;
        @Getter
        private String avatarUrl;
        private boolean avatarProvided;

        public void setAvatarUrl(String avatarUrl) {
            this.avatarProvided = true;
            this.avatarUrl = avatarUrl;
        }

        public boolean hasAvatarUrl() {
            return avatarProvided;
        }
    }

    public record Password(
            @NotBlank @Size(max = 128) String currentPassword,
            @NotBlank @Size(min = 8, max = 128) String newPassword) {}

    public record Status(@NotNull UserStatus status) {}

    public record Roles(@NotNull Set<@NotBlank @Size(max = 50) String> roles) {}
}
