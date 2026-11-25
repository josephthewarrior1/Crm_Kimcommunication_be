package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/tagtog/management/users/{subject}/permissions")
public class TagtogRoleManagementController {
    private final TagtogRoleManagementService service;

    public TagtogRoleManagementController(TagtogRoleManagementService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<TagtogRoleManagementService.Permissions> read(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Tagtog-Company", required = false) String company,
            @RequestHeader(value = "X-Tagtog-Actor", required = false) String actor,
            @PathVariable String subject) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.read(authorization, company, actor, subject));
    }

    @PutMapping
    public ResponseEntity<TagtogRoleManagementService.Permissions> replace(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Tagtog-Company", required = false) String company,
            @RequestHeader(value = "X-Tagtog-Actor", required = false) String actor,
            @PathVariable String subject, @RequestBody JsonNode body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(service.replace(authorization, company, actor, subject, body));
    }

    @ExceptionHandler(TagtogException.class)
    public ResponseEntity<Map<String, String>> rejected(TagtogException error) {
        return ResponseEntity.status(error.status).cacheControl(CacheControl.noStore())
                .body(Map.of("error", error.code, "message", error.getMessage()));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, String>> unavailable() {
        return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
                .body(Map.of("error", "CRM_MANAGEMENT_UNAVAILABLE", "message", "CRM permission management is unavailable"));
    }
}
