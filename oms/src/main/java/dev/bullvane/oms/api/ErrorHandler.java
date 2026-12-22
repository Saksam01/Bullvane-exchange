package dev.bullvane.oms.api;

import dev.bullvane.oms.common.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Every error is {@code {"error":{"code","message"}}} with a stable code clients can switch on. */
@RestControllerAdvice
public class ErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Dtos.ErrorBody> api(ApiException e) {
        return body(e.status(), e.code(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Dtos.ErrorBody> invalid(MethodArgumentNotValidException e) {
        var f = e.getBindingResult().getFieldErrors().stream().findFirst();
        String msg = f.map(x -> x.getField() + " " + x.getDefaultMessage()).orElse("Invalid request");
        return body(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", msg);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    ResponseEntity<Dtos.ErrorBody> unreadable(Exception e) {
        return body(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e instanceof MissingRequestHeaderException m
                ? "Missing header " + m.getHeaderName() : "Malformed JSON body");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Dtos.ErrorBody> unexpected(Exception e) {
        log.error("Unhandled error", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "Something went wrong");
    }

    private static ResponseEntity<Dtos.ErrorBody> body(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new Dtos.ErrorBody(new Dtos.ErrorBody.Error(code, message)));
    }

    /** For filters that run before Spring MVC (the security entry point). */
    public static void write(HttpServletResponse res, HttpStatus status, String code, String message) throws IOException {
        res.setStatus(status.value());
        res.setContentType("application/json");
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message.replace("\"", "'") + "\"}}");
    }
}
