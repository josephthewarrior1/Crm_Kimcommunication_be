package com.crm.tagtog;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

class TagtogClientDirectoryAuthorizationTest {
    private static final String TOKEN = "native-session";
    private static final String SUBJECT = "41";
    private final ObjectMapper json = new ObjectMapper();
    private final TagtogService service = spy(new TagtogService(new TagtogProperties(), null, null, null, null, org.mockito.Mockito.mock(com.crm.service.AuditLogService.class)));

    @Test void nativeClientCannotReadGeneralDirectoriesOrTheEventContactPicker() throws Exception {
        identity(Role.USER, null);
        for (String path : List.of("/api/companies", "/api/companies/list", "/api/companies/filter-options",
                "/api/companies/91", "/api/companies/91/branches", "/api/databases/", "/api/databases/list",
                "/api/databases/export", "/api/databases/filter-options", "/api/databases/32",
                "/api/databases/32/emails", "/api/databases/32/event-participants",
                "/api/events/88/available-databases", "/api/events/088/available-databases/")) {
            for (String method : List.of("GET", "HEAD")) {
                var denied = assertThrows(TagtogException.class, () -> service.authorize(TOKEN, method, path));
                assertEquals(403, denied.status);
                assertEquals("CRM_DIRECTORY_ACCESS_REQUIRED", denied.code);
            }
        }
    }

    @Test void clientEventReadsStillReachTheExistingEventAuthorization() throws Exception {
        var client = identity(Role.USER, null);
        for (String path : List.of("/api/events", "/api/events/list", "/api/events/filter-options", "/api/events/88",
                "/api/events/88/participants", "/api/events/88/participants/summary",
                "/api/events/88/participants/filter-options", "/api/events/88/participants/export",
                "/api/events/88/statistics", "/api/events/88/eligible-managers")) {
            assertSame(client, service.authorize(TOKEN, "GET", path));
        }
    }

    @Test void administratorsAndPicsKeepNativeDirectoryAccess() throws Exception {
        for (Role role : List.of(Role.ADMIN, Role.MANAGER)) {
            var operator = identity(role, null);
            for (String path : List.of("/api/companies/list", "/api/databases/export", "/api/events/88/available-databases")) {
                assertSame(operator, service.authorize(TOKEN, "GET", path));
            }
        }
    }

    @Test void serviceIdentityKeepsItsExistingSignedConnectorRouteBoundary() throws Exception {
        var scope = new TagtogServiceScope(new UUID(0, 1), 1, new UUID(0, 2), 1, "SYNC", 7, 88,
                new UUID(0, 3), new UUID(0, 4), new UUID(0, 5), 35, 88, 12);
        var serviceActor = identity(Role.MANAGER, scope);
        assertSame(serviceActor, service.authorize(TOKEN, "GET", "/api/integrations/tagtog/projects/88/link"));
        var denied = assertThrows(TagtogException.class, () -> service.authorize(TOKEN, "GET", "/api/companies/list"));
        assertEquals("CONNECTOR_SERVICE_SCOPE_DENIED", denied.code);
    }

    private AppUser identity(Role role, TagtogServiceScope scope) throws Exception {
        var user = AppUser.builder().id(17L).roles(Set.of(role)).allowedEventIds(Set.of(88L)).build();
        // Give the central fixture full CRUD to prove it cannot override the application-owned role.
        var access = json.readTree("""
                {"active":true,"hasSystemAccess":true,"user":{"id":41},"actorType":"%s",
                 "permissions":[{"systemCode":"CRM","featureCode":"workspace","canView":true,
                                  "canCreate":true,"canEdit":true,"canDelete":true}]}
                """.formatted(scope == null ? "HUMAN" : "SERVICE"));
        doReturn(new TagtogService.NativeIdentity(user, scope, access, SUBJECT)).when(service).identity(TOKEN);
        return user;
    }
}
