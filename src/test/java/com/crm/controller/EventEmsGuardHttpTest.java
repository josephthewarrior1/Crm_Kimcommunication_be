package com.crm.controller;

import com.crm.config.GlobalExceptionHandler;
import com.crm.domain.AppUser;
import com.crm.domain.EmsSource;
import com.crm.domain.Role;
import com.crm.repository.EventRepository;
import com.crm.service.EmsService;
import com.crm.service.EmsV2Client;
import com.crm.service.SecurityHelper;
import com.crm.tagtog.TagtogProperties;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestTemplate;

import java.util.Set;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class EventEmsGuardHttpTest {
    @Test void realTagtogServiceGuardReturns503BeforeAnyLegacyOrV2NetworkRequest() throws Exception {
        EmsService service = new EmsService();
        TagtogProperties central = new TagtogProperties();
        central.enabled = true;
        ReflectionTestUtils.setField(service, "tagtogConfig", central);
        ReflectionTestUtils.setField(service, "emsIntegrationEnabled", true);
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer network = MockRestServiceServer.bindTo(rest).build();
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        EmsV2Client v2 = mock(EmsV2Client.class);
        ReflectionTestUtils.setField(service, "emsV2Client", v2);

        SecurityHelper security = mock(SecurityHelper.class);
        AppUser actor = AppUser.builder().id(1L).roles(Set.of(Role.ADMIN)).build();
        when(security.getAuthenticatedUser("Bearer fixture")).thenReturn(actor);
        EventRepository events = mock(EventRepository.class);
        EventController controller = new EventController();
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "eventRepository", events);
        ReflectionTestUtils.setField(controller, "emsService", service);
        MockMvc mvc = standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();

        for (EmsSource source : EmsSource.values()) {
            for (String route : new String[]{"/api/events/ems-upcoming", "/api/events/ems-participants/42"}) {
                mvc.perform(get(route).param("source", source.name()).header("Authorization", "Bearer fixture"))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(content().string("Use the company-scoped TAGTOG connector in this environment"));
            }
        }
        network.verify();
        verifyNoInteractions(v2, events);
    }
}
