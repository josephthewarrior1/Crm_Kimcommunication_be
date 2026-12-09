package com.crm.integration;

import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Native CRM reads its own event links using the current user's ordinary SSO session. */
@RestController
@RequestMapping("/api/integrations/tagtog/events")
public class ProjectConnectorEventController {
    private final TagtogService login;
    private final ProjectConnectorEventService service;
    private final ProjectConnectorConfig config;

    public ProjectConnectorEventController(TagtogService login, ProjectConnectorEventService service, ProjectConnectorConfig config) {
        this.login = login;
        this.service = service;
        this.config = config;
    }

    @GetMapping("/{eventId}/context")
    public ResponseEntity<?> context(@PathVariable String eventId, HttpServletRequest request) {
        var actor = login.authorize(TagtogService.bearer(request.getHeader("Authorization")),
                request.getMethod(), request.getRequestURI());
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(service.context(eventId(eventId), actor));
    }

    @GetMapping("/{eventId}/sync-pics")
    public ResponseEntity<?> syncPics(@PathVariable String eventId, HttpServletRequest request) {
        config.verify("", request.getHeader("X-Tagtog-Connector-Time"), request.getHeader("X-Tagtog-Connector-Signature"),
                request.getMethod(), request.getRequestURI());
        var actor = login.authorize(TagtogService.bearer(request.getHeader("Authorization")),
                request.getMethod(), request.getRequestURI());
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(service.syncPics(eventId(eventId), actor));
    }

    private static long eventId(String eventId) {
        try {
            if (!eventId.matches("[1-9][0-9]*")) throw new IllegalArgumentException();
            return Long.parseLong(eventId);
        } catch (RuntimeException ex) {
            throw new TagtogException(400, "CONNECTOR_INVALID_EVENT", "Choose a valid CRM event");
        }
    }
}
