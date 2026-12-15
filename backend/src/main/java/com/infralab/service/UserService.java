package com.infralab.service;

import com.infralab.dto.PageResponse;
import com.infralab.dto.UserRequests;
import com.infralab.dto.UserResponse;
import com.infralab.entity.User;
import com.infralab.enums.ErrorCode;
import com.infralab.enums.UserStatus;
import com.infralab.exception.BusinessException;
import com.infralab.mapper.UserMapper;
import com.infralab.repository.UserRepository;
import com.infralab.security.SessionPrincipal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class UserService {
    private final UserRepository users;
    private final RoleService roles;
    private final PasswordEncoder passwords;

    @Transactional(readOnly = true)
    public UserResponse get(UUID id) {
        return users.findById(id).map(UserMapper::toResponse).orElseThrow(UserService::userNotFound);
    }

    @Transactional(readOnly = true)
    public PageResponse<UserResponse> list(int page, int size) {
        var sort = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id"));
        return PageResponse.from(users.findAll(PageRequest.of(page, size, sort)).map(UserMapper::toResponse));
    }

    @Transactional
    public UserResponse updateProfile(SessionPrincipal principal, UserRequests.Profile request) {
        var user = lockAuthenticatedUser(principal);
        user.updateProfile(request.getDisplayName(), request.hasAvatarUrl(), request.getAvatarUrl(), Instant.now());
        return flushAndMap(user);
    }

    @Transactional
    public void changePassword(SessionPrincipal principal, UserRequests.Password request) {
        var user = lockAuthenticatedUser(principal);
        if (!passwords.matches(request.currentPassword(), user.getPasswordHash())) {
            throw new BusinessException(ErrorCode.INCORRECT_CURRENT_PASSWORD);
        }
        user.changePassword(passwords.encode(request.newPassword()));
    }

    @Transactional
    public UserResponse changeStatus(UUID id, UserStatus status) {
        var user = lockUser(id);
        user.changeStatus(status);
        return flushAndMap(user);
    }

    @Transactional
    public UserResponse replaceRoles(UUID id, Set<String> names) {
        var user = lockUser(id);
        user.replaceRoles(roles.resolve(names), Instant.now());
        return flushAndMap(user);
    }

    private UserResponse flushAndMap(User user) {
        users.flush();
        return UserMapper.toResponse(user);
    }

    private User lockAuthenticatedUser(SessionPrincipal principal) {
        var user = lockUser(principal.userId());
        if (user.getStatus() != UserStatus.ACTIVE || !principal.matches(user)) {
            throw new BusinessException(ErrorCode.AUTHENTICATION_REQUIRED);
        }
        return user;
    }

    private User lockUser(UUID id) {
        return users.findByIdForUpdate(id).orElseThrow(UserService::userNotFound);
    }

    private static BusinessException userNotFound() {
        return new BusinessException(ErrorCode.USER_NOT_FOUND);
    }
}
