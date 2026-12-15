package com.infralab.enums;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

@Getter
@RequiredArgsConstructor
public enum ErrorCode {
    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "Invalid username or password."),
    AUTHENTICATION_REQUIRED(HttpStatus.UNAUTHORIZED, "Sign in again."),
    ACCESS_DENIED(HttpStatus.FORBIDDEN, "Access is denied."),
    INVALID_CSRF_TOKEN(HttpStatus.FORBIDDEN, "A valid CSRF token is required."),
    USER_NOT_FOUND(HttpStatus.NOT_FOUND, "User was not found."),
    USERNAME_ALREADY_IN_USE(HttpStatus.CONFLICT, "Username is already in use."),
    EMAIL_ALREADY_IN_USE(HttpStatus.CONFLICT, "Email is already in use."),
    INCORRECT_CURRENT_PASSWORD(HttpStatus.BAD_REQUEST, "Current password is incorrect."),
    UNKNOWN_ROLE(HttpStatus.BAD_REQUEST, "One or more role names are unknown."),
    DEFAULT_ROLE_UNAVAILABLE(HttpStatus.INTERNAL_SERVER_ERROR, "Account registration is unavailable."),
    LAB_SLUG_EXISTS(HttpStatus.CONFLICT, "Lab slug is already in use.");

    private final HttpStatus status;
    private final String message;
}
