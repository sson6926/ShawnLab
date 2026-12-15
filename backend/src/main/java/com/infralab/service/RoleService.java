package com.infralab.service;

import com.infralab.entity.Role;
import com.infralab.enums.ErrorCode;
import com.infralab.exception.BusinessException;
import com.infralab.repository.RoleRepository;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class RoleService {
    private final RoleRepository roles;

    public List<Role> defaultRoles() {
        var defaults = roles.findAllByNameIn(Set.of("USER"));
        if (defaults.isEmpty()) {
            throw new BusinessException(ErrorCode.DEFAULT_ROLE_UNAVAILABLE);
        }
        return defaults;
    }

    public List<Role> resolve(Set<String> names) {
        var resolved = roles.findAllByNameIn(names);
        if (resolved.size() != names.size()) {
            throw new BusinessException(ErrorCode.UNKNOWN_ROLE);
        }
        return resolved;
    }
}
