package com.infralab.exception;

import com.infralab.enums.ErrorCode;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(BusinessException.class)
    public ProblemDetail businessException(BusinessException exception) {
        return problem(exception.getErrorCode());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail duplicateAccount(DataIntegrityViolationException exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                if ("uq_users_username".equals(violation.getConstraintName())) {
                    return problem(ErrorCode.USERNAME_ALREADY_IN_USE);
                }
                if ("uq_users_email".equals(violation.getConstraintName())) {
                    return problem(ErrorCode.EMAIL_ALREADY_IN_USE);
                }
            }
        }
        throw exception;
    }

    private static ProblemDetail problem(ErrorCode errorCode) {
        var problem = ProblemDetail.forStatusAndDetail(errorCode.getStatus(), errorCode.getMessage());
        problem.setProperty("code", errorCode.name());
        return problem;
    }
}
