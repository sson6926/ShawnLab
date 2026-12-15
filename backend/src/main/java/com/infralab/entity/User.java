package com.infralab.entity;

import com.infralab.enums.UserStatus;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User {
    @Id
    private UUID id;

    @Column(nullable = false, length = 50)
    private String username;

    @Column(nullable = false, length = 255)
    private String email;

    @Column(nullable = false, length = 255)
    private String passwordHash;

    @Column(nullable = false, length = 150)
    private String displayName;

    @Column(columnDefinition = "text")
    private String avatarUrl;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private UserStatus status;

    @Column(nullable = false)
    private boolean emailVerified;

    private Instant lastLoginAt;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "user", cascade = CascadeType.ALL, orphanRemoval = true)
    @Getter(AccessLevel.NONE)
    private Set<UserRole> roleAssignments = new HashSet<>();

    public User(String username, String email, String passwordHash, String displayName, Instant now) {
        this.id = UUID.randomUUID();
        this.username = username;
        this.email = email;
        this.passwordHash = passwordHash;
        this.displayName = displayName;
        this.status = UserStatus.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void updateProfile(String displayName, boolean replaceAvatar, String avatarUrl, Instant now) {
        if (displayName != null) {
            this.displayName = displayName;
        }
        if (replaceAvatar) {
            this.avatarUrl = avatarUrl;
        }
        this.updatedAt = now;
    }

    public void changePassword(String passwordHash, Instant now) {
        this.passwordHash = passwordHash;
        this.updatedAt = now;
    }

    public void recordLogin(Instant now) {
        this.lastLoginAt = now;
        this.updatedAt = now;
    }

    public void changeStatus(UserStatus status, Instant now) {
        if (this.status != status) {
            this.status = status;
            this.updatedAt = now;
        }
    }

    public void replaceRoles(Collection<Role> roles, Instant now) {
        var requestedIds = roles.stream().map(Role::getId).collect(Collectors.toSet());
        boolean removed = roleAssignments.removeIf(assignment -> !requestedIds.contains(assignment.getRole().getId()));
        var existingIds = roleAssignments.stream()
                .map(assignment -> assignment.getRole().getId())
                .collect(Collectors.toSet());
        var added = roles.stream().filter(role -> !existingIds.contains(role.getId())).toList();
        added.forEach(role -> roleAssignments.add(new UserRole(this, role, now)));
        if (removed || !added.isEmpty()) {
            this.updatedAt = now;
        }
    }

    public Set<String> getRoleNames() {
        return roleAssignments.stream().map(assignment -> assignment.getRole().getName())
                .collect(Collectors.toUnmodifiableSet());
    }
}
