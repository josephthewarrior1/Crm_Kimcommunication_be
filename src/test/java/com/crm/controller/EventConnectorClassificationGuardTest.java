package com.crm.controller;

import com.crm.domain.*;
import com.crm.integration.ProjectConnectorClassificationService;
import com.crm.repository.*;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventConnectorClassificationGuardTest {
    @Test void suppliedCreateIdentityCannotMergeAnExistingEventForAdminOrManager() {
        for(Role role:List.of(Role.ADMIN,Role.MANAGER)) {
            var f=new Fixture(role);Event malicious=Event.builder().id(18L).name("New synthetic name").syncDestination(DatabaseDestination.PARTICIPANT).build();
            assertEquals(400,f.controller.createEvent(malicious,"test").getStatusCode().value());verifyNoInteractions(f.events,f.participants,f.classification);
        }
    }
    @Test void linkedLegacyNativePatchAndEditStopBeforeProfilesOrOtherEventFieldsChange() {
        Fixture f=new Fixture(Role.ADMIN);when(f.classification.linkedEvent(18)).thenReturn(true);
        assertEquals(409,f.controller.setSyncDestination(18L,Map.of("destination","participant"),"test").getStatusCode().value());
        Event input=Event.builder().name("Must not rename").syncDestination(DatabaseDestination.PARTICIPANT).build();
        var response=f.controller.updateEvent(18L,input,"test");assertEquals(409,response.getStatusCode().value());assertTrue(response.getBody().toString().contains("Data terhubung"));
        assertNull(f.event.getSyncDestination());assertEquals("Original event",f.event.getName());verify(f.events,never()).save(any());verifyNoInteractions(f.participants);
    }
    @Test void storedTypeDoesNotRequireAnotherChoiceOrInvokeClassificationMigration() {
        Fixture f=new Fixture(Role.ADMIN);f.event.setSyncDestination(DatabaseDestination.COMPANY);when(f.events.save(any())).thenAnswer(c->c.getArgument(0));
        assertEquals(200,f.controller.setSyncDestination(18L,Map.of("destination","company"),"test").getStatusCode().value());
        assertEquals(DatabaseDestination.COMPANY,f.event.getSyncDestination());verifyNoInteractions(f.classification,f.participants);
    }
    private static final class Fixture {
        final EventController controller=new EventController();final EventRepository events=mock(EventRepository.class);final EventParticipantRepository participants=mock(EventParticipantRepository.class);final ProjectConnectorClassificationService classification=mock(ProjectConnectorClassificationService.class);final SecurityHelper security=spy(new SecurityHelper());
        final Event event=Event.builder().id(18L).name("Original event").build();
        Fixture(Role role){doReturn(AppUser.builder().id(7L).roles(Set.of(role)).allowedEventIds(Set.of(18L)).build()).when(security).getAuthenticatedUser("test");when(events.findForSyncById(18L)).thenReturn(Optional.of(event));ReflectionTestUtils.setField(controller,"eventRepository",events);ReflectionTestUtils.setField(controller,"eventParticipantRepository",participants);ReflectionTestUtils.setField(controller,"connectorClassification",classification);ReflectionTestUtils.setField(controller,"securityHelper",security);}
    }
}
