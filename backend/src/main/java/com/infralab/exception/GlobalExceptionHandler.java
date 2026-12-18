package com.infralab.exception;

import com.infralab.enums.ErrorCode;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(LabProblem.class)
    public ResponseEntity<ProblemDetail> labProblem(LabProblem exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(exception.getBody());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail unreadableRequest() {
        return badRequest("INVALID_REQUEST_BODY", "Send a valid JSON request body.");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ProblemDetail invalidParameter(MethodArgumentTypeMismatchException exception) {
        var body = badRequest("INVALID_PARAMETER", "A request parameter has an invalid format.");
        body.setProperty("errors", java.util.List.of(new LabProblem.FieldError(exception.getName(), "TYPE_MISMATCH", "Invalid value.")));
        return body;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail invalidBody(MethodArgumentNotValidException exception) {
        var body = badRequest("VALIDATION_FAILED", "The request has invalid fields.");
        body.setProperty("errors", exception.getFieldErrors().stream().map(error -> new LabProblem.FieldError(
                error.getField(), "INVALID_VALUE", error.getDefaultMessage())).toList());
        return body;
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ProblemDetail invalidArguments(HandlerMethodValidationException exception) {
        if (exception.isForReturnValue()) return exception.getBody();
        return badRequest("VALIDATION_FAILED", "The request parameters do not satisfy their constraints.");
    }

    @ExceptionHandler(BusinessException.class)
    public ProblemDetail businessException(BusinessException exception) {
        return problem(exception.getErrorCode());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail handleDataIntegrityViolation(DataIntegrityViolationException exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                String constraint = violation.getConstraintName();
                if (constraint != null) {
                    var errorCode = switch (constraint) {
                        case "uq_users_username" -> ErrorCode.USERNAME_ALREADY_IN_USE;
                        case "uq_users_email" -> ErrorCode.EMAIL_ALREADY_IN_USE;
                        case "uq_labs_slug" -> ErrorCode.LAB_SLUG_EXISTS;
                        default -> null;
                    };
                    if (errorCode != null) {
                        return problem(errorCode);
                    }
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

    private static ProblemDetail badRequest(String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
