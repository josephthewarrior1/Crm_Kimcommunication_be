package com.crm.integration;

import com.crm.config.GlobalExceptionHandler;
import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class ProjectConnectorEventControllerTest {
    private static final String ROUTE = "/api/integrations/tagtog/events/18/context";
    private MockMvc mvc;
    private TagtogService login;
    private ProjectConnectorEventService service;
    private AppUser actor;

    @BeforeEach void setup() {
        login = mock(TagtogService.class);
        service = mock(ProjectConnectorEventService.class);
        actor = AppUser.builder().id(7L).roles(Set.of(Role.USER)).allowedEventIds(Set.of(18L)).build();
        when(login.authorize(any(), anyString(), anyString())).thenReturn(actor);
        when(service.context(18L, actor)).thenReturn(Map.of("companyId", 3, "eventId", 18, "linked", false));
        mvc = MockMvcBuilders.standaloneSetup(new ProjectConnectorEventController(login, service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test void ordinaryNativeSsoCanReadWithoutAnExternalHmac() throws Exception {
        var response = mvc.perform(get(ROUTE).header("Authorization", "Bearer " + "a".repeat(43)))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        assertEquals("no-store", response.getHeader("Cache-Control"));
        assertTrue(response.getContentAsString().contains("\"linked\":false"));
        verify(login).authorize("a".repeat(43), "GET", ROUTE);
        verify(service).context(18L, actor);
    }

    @Test void missingOrExpiredNativeSessionCannotReadMetadata() throws Exception {
        when(login.authorize(any(), anyString(), anyString()))
                .thenThrow(new TagtogException(401, "TAGTOG_LOGIN_REQUIRED", "Login required"));
        assertEquals(401, mvc.perform(get(ROUTE)).andReturn().getResponse().getStatus());
        verifyNoInteractions(service);
    }

    @Test void foreignCompanyOrRevokedLiveIamPermissionCannotReachMetadataService() throws Exception {
        when(login.authorize(any(), anyString(), anyString()))
                .thenThrow(new TagtogException(403, "CRM_ACCESS_DENIED", "Access denied"));
        assertEquals(403, mvc.perform(get(ROUTE).header("Authorization", "Bearer " + "a".repeat(43)))
                .andReturn().getResponse().getStatus());
        verifyNoInteractions(service);
    }

    @Test void invalidEventIdentitiesAreRejectedBeforeAnyMetadataLookup() throws Exception {
        for (String value : List.of("0", "-1", "1.5", "01", "9223372036854775808")) {
            assertEquals(400, mvc.perform(get("/api/integrations/tagtog/events/" + value + "/context"))
                    .andReturn().getResponse().getStatus());
        }
        verifyNoInteractions(service);
    }

    @Test void contextEndpointHasNoMutationMethod() throws Exception {
        // The existing global CRM exception handler wraps unsupported methods as 500.
        // The security property here is denial before any metadata service invocation.
        assertTrue(mvc.perform(post(ROUTE)).andReturn().getResponse().getStatus() >= 400);
        verifyNoInteractions(service);
    }
}
