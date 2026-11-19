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

    public ProjectConnectorEventController(TagtogService login, ProjectConnectorEventService service) {
        this.login = login;
        this.service = service;
    }

    @GetMapping("/{eventId}/context")
    public ResponseEntity<?> context(@PathVariable String eventId, HttpServletRequest request) {
        var actor = login.authorize(TagtogService.bearer(request.getHeader("Authorization")),
                request.getMethod(), request.getRequestURI());
        long id;
        try {
            if (!eventId.matches("[1-9][0-9]*")) throw new IllegalArgumentException();
            id = Long.parseLong(eventId);
        } catch (RuntimeException ex) {
            throw new TagtogException(400, "CONNECTOR_INVALID_EVENT", "Choose a valid CRM event");
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(service.context(id, actor));
    }
}
