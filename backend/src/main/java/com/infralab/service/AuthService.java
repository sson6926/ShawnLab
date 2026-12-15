package com.infralab.service;

import com.infralab.dto.AuthRequests;
import com.infralab.dto.UserResponse;
import com.infralab.entity.User;
import com.infralab.enums.ErrorCode;
import com.infralab.enums.UserStatus;
import com.infralab.exception.BusinessException;
import com.infralab.mapper.UserMapper;
import com.infralab.repository.UserRepository;
import com.infralab.security.SessionPrincipal;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    private final UserRepository users;
    private final RoleService roles;
    private final PasswordEncoder passwords;
    private final EntityManager entityManager;
    private final String dummyHash;

    public AuthService(UserRepository users, RoleService roles, PasswordEncoder passwords, EntityManager entityManager) {
        this.users = users;
        this.roles = roles;
        this.passwords = passwords;
        this.entityManager = entityManager;
        this.dummyHash = passwords.encode("unused-login-placeholder");
    }

    @Transactional
    public UserResponse register(AuthRequests.Register request) {
        var now = Instant.now();
        var user = new User(request.username(), request.email(), passwords.encode(request.password()),
                request.displayName());
        user.replaceRoles(roles.defaultRoles(), now);
        entityManager.persist(user);
        return UserMapper.toResponse(user);
    }

    @Transactional
    public LoginResult login(AuthRequests.Login request) {
        var candidate = users.findByUsername(request.username());
        String checkedHash = candidate.map(User::getPasswordHash).orElse(dummyHash);
        if (!passwords.matches(request.password(), checkedHash) || candidate.isEmpty()) {
            throw invalidCredentials();
        }

        // Reload under a write lock in case another request changed the password or status.
        entityManager.detach(candidate.get());
        var user = users.findByIdForUpdate(candidate.get().getId()).orElseThrow(AuthService::invalidCredentials);
        if (!user.getPasswordHash().equals(checkedHash) || user.getStatus() != UserStatus.ACTIVE) {
            throw invalidCredentials();
        }
        user.recordLogin(Instant.now());
        users.flush();
        return new LoginResult(SessionPrincipal.from(user), UserMapper.toResponse(user));
    }

    @Transactional(readOnly = true)
    public Optional<Set<String>> authenticatedRoles(SessionPrincipal principal) {
        return users.findById(principal.userId())
                .filter(user -> user.getStatus() == UserStatus.ACTIVE && principal.matches(user))
                .map(User::getRoleNames);
    }

    private static BusinessException invalidCredentials() {
        return new BusinessException(ErrorCode.INVALID_CREDENTIALS);
    }

    public record LoginResult(SessionPrincipal principal, UserResponse user) {}
}
