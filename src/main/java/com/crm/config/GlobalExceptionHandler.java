package com.crm.config;

import com.crm.tagtog.TagtogProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @Autowired(required = false)
    private TagtogProperties tagtogConfig;

    @ExceptionHandler(com.crm.tagtog.TagtogException.class)
    public ResponseEntity<?> handleTagtog(com.crm.tagtog.TagtogException ex) {
        return ResponseEntity.status(ex.status).header("Cache-Control", "no-store")
                .body(java.util.Map.of("error", ex.code, "message", ex.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<String> handleResponseStatus(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).headers(ex.getHeaders())
                .header("Cache-Control", "no-store")
                .body(ex.getReason() != null ? ex.getReason() : ex.getStatusCode().toString());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> handleIllegalArgument(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().header("Cache-Control", "no-store").body(ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> handleGenericException(Exception ex) {
        String message = tagtogConfig != null && tagtogConfig.enabled
                ? "An unexpected error occurred." : "An error occurred: " + ex.getMessage();
        return ResponseEntity.internalServerError().header("Cache-Control", "no-store").body(message);
    }
}
