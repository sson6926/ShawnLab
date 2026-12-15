package com.infralab.controller;

import com.infralab.dto.UserRequests;
import com.infralab.dto.UserResponse;
import com.infralab.security.SessionPrincipal;
import com.infralab.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/users/me")
@RequiredArgsConstructor
public class UserController {
    private final UserService users;

    @GetMapping
    public UserResponse me(@AuthenticationPrincipal SessionPrincipal principal) {
        return users.get(principal.userId());
    }

    @PatchMapping
    public UserResponse updateProfile(@AuthenticationPrincipal SessionPrincipal principal,
            @Valid @RequestBody UserRequests.Profile profile) {
        return users.updateProfile(principal, profile);
    }

    @PutMapping("/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void changePassword(@AuthenticationPrincipal SessionPrincipal principal,
            @Valid @RequestBody UserRequests.Password password, HttpServletRequest request,
            HttpServletResponse response) {
        users.changePassword(principal, password);
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        new SecurityContextLogoutHandler().logout(request, response, authentication);
    }
}
