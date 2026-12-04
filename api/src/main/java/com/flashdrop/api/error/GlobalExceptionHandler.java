package com.flashdrop.api.error;

import com.flashdrop.api.config.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ProblemDetailFactory problemDetailFactory;

    public GlobalExceptionHandler() {
        this(new ProblemDetailFactory());
    }

    @Autowired
    public GlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
        this.problemDetailFactory = problemDetailFactory;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(
            MethodArgumentNotValidException ex,
            HttpServletRequest request
    ) {
        List<Map<String, String>> fieldErrors = new ArrayList<>();
        for (FieldError err : ex.getBindingResult().getFieldErrors()) {
            String field = normalizeFieldName(err.getField());
            String message = err.getDefaultMessage() != null ? err.getDefaultMessage() : "invalid value";
            Map<String, String> item = new LinkedHashMap<>();
            item.put("field", field);
            item.put("message", message);
            fieldErrors.add(item);
        }
        ex.getBindingResult().getGlobalErrors().forEach(err -> {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("field", normalizeFieldName(err.getObjectName()));
            item.put("message", err.getDefaultMessage() != null ? err.getDefaultMessage() : "invalid object");
            fieldErrors.add(item);
        });
        boolean isInvalidCloseTime = !ex.getBindingResult().getFieldErrors().isEmpty()
                && ex.getBindingResult().getGlobalErrors().isEmpty()
                && ex.getBindingResult().getFieldErrors().stream()
                        .allMatch(err -> "FutureClock".equals(err.getCode()));
        String code = isInvalidCloseTime ? "INVALID_CLOSE_TIME" : "VALIDATION_ERROR";
        String message = isInvalidCloseTime ? "close_time must be in the future" : "Request validation failed";

        return buildProblem(
                HttpStatus.BAD_REQUEST,
                code,
                "Bad Request",
                message,
                fieldErrors,
                request
        );
    }

    @ExceptionHandler(DomainValidationException.class)
    public ResponseEntity<ProblemDetail> handleDomainValidation(
            DomainValidationException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.BAD_REQUEST,
                ex.getCode(),
                "Bad Request",
                ex.getMessage(),
                ex.getDetails(),
                request
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleNotReadable(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {
        UnrecognizedPropertyException unrecognized = findCause(ex, UnrecognizedPropertyException.class);
        if (unrecognized != null) {
            String propertyName = unrecognized.getPropertyName();
            return buildProblem(
                    HttpStatus.BAD_REQUEST,
                    "UNKNOWN_FIELD",
                    "Bad Request",
                    "Unknown field in request body: " + propertyName,
                    Map.of("unknown_field", propertyName),
                    request
            );
        }
        return buildProblem(
                HttpStatus.BAD_REQUEST,
                "MALFORMED_REQUEST",
                "Bad Request",
                "Malformed JSON request body",
                Map.of(),
                request
        );
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ProblemDetail> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.BAD_REQUEST,
                "INVALID_PARAMETER",
                "Bad Request",
                "Invalid value for parameter '" + ex.getName() + "'",
                Map.of("parameter", ex.getName()),
                request
        );
    }

    @ExceptionHandler(UnauthorizedException.class)
    public ResponseEntity<ProblemDetail> handleUnauthorized(
            UnauthorizedException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.UNAUTHORIZED,
                ex.getCode(),
                "Unauthorized",
                ex.getMessage(),
                ex.getDetails(),
                request
        );
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ProblemDetail> handleForbidden(
            ForbiddenException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.FORBIDDEN,
                ex.getCode(),
                "Forbidden",
                ex.getMessage(),
                ex.getDetails(),
                request
        );
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleResourceNotFound(
            ResourceNotFoundException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                ex.getMessage(),
                Map.of("resource", ex.getResource(), "id", ex.getIdentifier()),
                request
        );
    }

    @ExceptionHandler(EmptyResultDataAccessException.class)
    public ResponseEntity<ProblemDetail> handleEmptyResult(
            EmptyResultDataAccessException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                "Requested resource was not found",
                Map.of(),
                request
        );
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNoResourceFound(
            NoResourceFoundException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                "Endpoint not found",
                Map.of(),
                request
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.METHOD_NOT_ALLOWED,
                "METHOD_NOT_ALLOWED",
                "Method Not Allowed",
                "HTTP method not supported",
                Map.of("method", ex.getMethod()),
                request
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) {
        return buildProblem(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "UNSUPPORTED_MEDIA_TYPE",
                "Unsupported Media Type",
                "Unsupported media type",
                Map.of(),
                request
        );
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ProblemDetail> handleDataAccess(
            DataAccessException ex,
            HttpServletRequest request
    ) {
        SQLException sqlException = findCause(ex, SQLException.class);
        String sqlState = sqlException != null ? sqlException.getSQLState() : null;

        if ("23505".equals(sqlState) || ex instanceof DuplicateKeyException) {
            return buildProblem(
                    HttpStatus.CONFLICT,
                    "CONFLICT",
                    "Conflict",
                    "Resource violates a unique constraint",
                    Map.of("sql_state", "23505"),
                    request
            );
        }
        if ("23514".equals(sqlState)) {
            return buildProblem(
                    HttpStatus.BAD_REQUEST,
                    "CHECK_VIOLATION",
                    "Bad Request",
                    "Request violates a database check constraint",
                    Map.of("sql_state", "23514"),
                    request
            );
        }
        if ("23503".equals(sqlState)) {
            return buildProblem(
                    HttpStatus.BAD_REQUEST,
                    "FOREIGN_KEY_VIOLATION",
                    "Bad Request",
                    "Referenced resource does not exist",
                    Map.of("sql_state", "23503"),
                    request
            );
        }

        String requestId = resolveRequestId(request);
        log.error("Database access error [request_id={}]", requestId, ex);
        return buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Internal Server Error",
                "An unexpected internal error occurred",
                Map.of(),
                request
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(
            Exception ex,
            HttpServletRequest request
    ) {
        String requestId = resolveRequestId(request);
        log.error("Unhandled exception [request_id={}]", requestId, ex);
        return buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Internal Server Error",
                "An unexpected internal error occurred",
                Map.of(),
                request
        );
    }

    private ResponseEntity<ProblemDetail> buildProblem(
            HttpStatus status,
            String code,
            String title,
            String message,
            Object details,
            HttpServletRequest request
    ) {
        ProblemDetail problem = problemDetailFactory.build(status, code, title, message, details, request);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private String resolveRequestId(HttpServletRequest request) {
        return problemDetailFactory.resolveRequestId(request);
    }

    private static <T extends Throwable> T findCause(Throwable root, Class<T> targetType) {
        Throwable current = root;
        while (current != null) {
            if (targetType.isInstance(current)) {
                return targetType.cast(current);
            }
            current = current.getCause();
        }
        return null;
    }

    private static String normalizeFieldName(String field) {
        if ("availableQtyWithinTotal".equals(field)) {
            return "available_qty";
        }
        return toSnakeCase(field);
    }

    private static String toSnakeCase(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length() + 4);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && input.charAt(i - 1) != '.' && input.charAt(i - 1) != '_') {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
