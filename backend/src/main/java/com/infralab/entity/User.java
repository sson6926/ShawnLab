package com.infralab.entity;

import com.infralab.enums.UserStatus;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "users")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class User extends BaseEntity {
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

    @OneToMany(mappedBy = "user", cascade = CascadeType.ALL, orphanRemoval = true)
    @Getter(AccessLevel.NONE)
    private Set<UserRole> roleAssignments = new HashSet<>();

    public User(String username, String email, String passwordHash, String displayName) {
        this.username = username;
        this.email = email;
        this.passwordHash = passwordHash;
        this.displayName = displayName;
        this.status = UserStatus.ACTIVE;
    }

    public void updateProfile(String displayName, boolean replaceAvatar, String avatarUrl, Instant now) {
        if (displayName != null) {
            this.displayName = displayName;
        }
        if (replaceAvatar) {
            this.avatarUrl = avatarUrl;
        }
        markUpdated(now);
    }

    public void changePassword(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    public void recordLogin(Instant now) {
        this.lastLoginAt = now;
    }

    public void changeStatus(UserStatus status) {
        this.status = status;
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
            // A change to the inverse collection alone may only write to user_roles.
            markUpdated(now);
        }
    }

    public Set<String> getRoleNames() {
        return roleAssignments.stream().map(assignment -> assignment.getRole().getName())
                .collect(Collectors.toUnmodifiableSet());
    }
}
