package io.fraudfort.orchestrator.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tools.jackson.core.JacksonException;

import java.util.List;
import java.util.Objects;

/**
 * Every 400 caused by the request document is an RFC 9457 problem ({@code application/problem+json})
 * with {@code title}, {@code detail} and an {@code errors} list of {@code "<field>: <message>"} entries.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex) {
        List<String> errors = ex.getBindingResult().getAllErrors().stream()
                .map(error -> {
                    String field = (error instanceof FieldError fe) ? fe.getField() : error.getObjectName();
                    return field + ": " + error.getDefaultMessage();
                })
                .sorted() // the validator reports violations in no particular order
                .toList();

        return badRequest("Validation failed", String.join("; ", errors), errors);
    }

    /**
     * Body missing, not JSON, not an object, or a value of the wrong type. Names the field when
     * the parser knows it, but never echoes the parser message (it contains Java class names).
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException ex) {
        String field = null;
        for (Throwable t = ex.getCause(); t != null && field == null; t = t.getCause()) {
            if (t instanceof JacksonException je) {
                field = je.getPath().stream()
                        .map(JacksonException.Reference::getPropertyName)
                        .filter(Objects::nonNull)
                        .reduce((a, b) -> a + "." + b)
                        .orElse(null);
            }
        }
        List<String> errors = field == null ? List.of() : List.of(field + ": invalid value");
        String detail = field == null
                ? "Request body is missing or is not a valid JSON object."
                : String.join("; ", errors);

        return badRequest("Malformed request body", detail, errors);
    }

    private static ResponseEntity<ProblemDetail> badRequest(String title, String detail, List<String> errors) {
        ProblemDetail problem = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
        problem.setTitle(title);
        problem.setDetail(detail);
        problem.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(problem);
    }
}
