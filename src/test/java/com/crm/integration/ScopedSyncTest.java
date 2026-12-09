package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.tagtog.TagtogException;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ScopedSyncTest {
    private static final ScopedSync WINDOW = new ScopedSync(101, 102, 103, 104, 105, 106, 107, "participant:synthetic");
    private static final AppUser ALLOWED = AppUser.builder().id(101L).build();
    private static final String PROJECTS = "/api/integrations/tagtog/projects/";

    private static ProjectConnectorRequest request(long project, long ems, long crm, long... registrations) {
        var rows = java.util.Arrays.stream(registrations)
            .mapToObj(id -> new ProjectConnectorRequest.Registration(id, null, "Test", "qa@example.test",
                 null, null, null, null, null, null)).toList();
        return new ProjectConnectorRequest(project, "hash", 1L, ems, crm, null, null, rows, List.of());
    }

    @Test void enabledWindowAcceptsOnlyItsManualRoutesAndActor() {
        WINDOW.event(104, ALLOWED);
        WINDOW.payload(request(102, 103, 104, 105), ALLOWED);
        WINDOW.route("GET", PROJECTS + "102/link");
        WINDOW.route("POST", PROJECTS + "preview");
        WINDOW.route("POST", PROJECTS + "apply");
        assertThrows(TagtogException.class, () -> WINDOW.principal(AppUser.builder().id(201L).build()));
        assertThrows(TagtogException.class, () -> WINDOW.event(204, ALLOWED));
        assertThrows(TagtogException.class, () -> WINDOW.route("GET", PROJECTS + "202/link"));
        assertThrows(TagtogException.class, () -> WINDOW.route("POST", PROJECTS + "102/background-access"));
        assertThrows(TagtogException.class, () -> WINDOW.route("POST", PROJECTS + "102/classification/apply"));
    }

    @Test void scopeRejectsAnotherProjectEventOrRegistration() {
        assertThrows(TagtogException.class, () -> WINDOW.payload(request(202, 103, 104, 105), ALLOWED));
        assertThrows(TagtogException.class, () -> WINDOW.payload(request(102, 203, 104, 105), ALLOWED));
        assertThrows(TagtogException.class, () -> WINDOW.payload(request(102, 103, 204, 105), ALLOWED));
        assertThrows(TagtogException.class, () -> WINDOW.payload(request(102, 103, 104, 205), ALLOWED));
        assertThrows(TagtogException.class, () -> WINDOW.payload(request(102, 103, 104, 105, 205), ALLOWED));
    }

    @Test void ordinaryConfigurationUsesOriginalTablesAndNeedsNoWindow() {
        var cfg = new ProjectConnectorConfig(null, null);
        String update = "UPDATE public.tagtog_crm_registration_links SET source_registered_at=?";
        assertNull(cfg.limit());
        assertEquals(update, cfg.updateMapping(update));
        cfg.scoped = true;
        assertEquals("UPDATE tagtog_scoped_sync.tagtog_crm_registration_links SET source_registered_at=?", cfg.updateMapping(update));
        assertThrows(IllegalArgumentException.class, () -> cfg.updateMapping("UPDATE public.events SET name=?"));
    }
}
