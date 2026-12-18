package com.infralab.exception;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

public final class LabProblem extends ErrorResponseException {
    public record FieldError(String path, String code, String message) {}

    public LabProblem(HttpStatus status, String code, String detail) {
        this(status, code, detail, List.of());
    }

    public LabProblem(HttpStatus status, String code, String detail, List<FieldError> errors) {
        super(status, ProblemDetail.forStatusAndDetail(status, detail), null);
        getBody().setProperty("code", code);
        if (!errors.isEmpty()) getBody().setProperty("errors", errors);
    }

    public static LabProblem missing(String code, String detail) {
        return new LabProblem(HttpStatus.NOT_FOUND, code, detail);
    }

    public static LabProblem conflict(String code, String detail) {
        return new LabProblem(HttpStatus.CONFLICT, code, detail);
    }
}
