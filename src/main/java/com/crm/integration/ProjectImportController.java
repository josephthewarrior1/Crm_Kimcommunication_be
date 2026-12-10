package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/integrations/tagtog/project-import")
public class ProjectImportController {
    private final ProjectConnectorConfig config;
    private final TagtogService login;
    private final ProjectImportService imports;
    private final ObjectMapper json;

    public ProjectImportController(ProjectConnectorConfig config, TagtogService login, ProjectImportService imports, ObjectMapper json) {
        this.config = config;
        this.login = login;
        this.imports = imports;
        this.json = json;
    }

    @GetMapping("/access")
    @Transactional(readOnly = true)
    public Object access(HttpServletRequest request) {
        var user = actor(request);
        var scope = verified("", request);
        return Map.of("companyId", scope.companyId(), "datasetId", scope.datasetId(), "canImport", true,
                "isAdmin", user.getRoles().contains(Role.ADMIN));
    }

    @PostMapping(value="/preview", consumes="application/json")
    @Transactional(readOnly = true)
    public Object preview(@RequestBody String raw, HttpServletRequest request) {
        return handle(raw, request, false);
    }

    @PostMapping(value="/apply", consumes="application/json")
    @Transactional
    public Object apply(@RequestBody String raw, HttpServletRequest request) {
        return handle(raw, request, true);
    }

    private Object handle(String raw, HttpServletRequest request, boolean applying) {
        var user = actor(request);
        var scope = verified(raw, request);
        try {
            return imports.review(scope, ProjectImportRequest.parse(json.readTree(raw), applying), user, applying);
        } catch (JsonProcessingException ex) {
            throw new TagtogException(400, "PROJECT_IMPORT_INVALID", "Invalid PMS project.");
        }
    }

    private ProjectConnectorConfig.ImportScope verified(String raw, HttpServletRequest request) {
        return config.verifyImport(raw, request.getHeader("X-Tagtog-Connector-Time"), request.getHeader("X-Tagtog-Connector-Signature"),
                request.getMethod(), request.getRequestURI());
    }

    private AppUser actor(HttpServletRequest request) {
        var user = login.authorize(TagtogService.bearer(request.getHeader("Authorization")), request.getMethod(), request.getRequestURI());
        if (user.getRoles() == null || !(user.getRoles().contains(Role.ADMIN) || user.getRoles().contains(Role.MANAGER)))
            throw new TagtogException(403, "PROJECT_IMPORT_ACCESS_DENIED", "A CRM administrator or manager is required.");
        return user;
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict() {
        return ResponseEntity.status(409).body(Map.of("error", "PROJECT_IMPORT_CONFLICT", "message", "The event binding changed. Preview again."));
    }
}
