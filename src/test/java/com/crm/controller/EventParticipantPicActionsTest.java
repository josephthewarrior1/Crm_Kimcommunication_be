package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Event;
import com.crm.domain.EventParticipant;
import com.crm.domain.Role;
import com.crm.repository.EventParticipantRepository;
import com.crm.repository.UserRepository;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventParticipantPicActionsTest {
    private static final long EVENT_ID = 23L;
    private static final String NOTES = "[Origin: Request] [PreEventApproval: approve] Catatan asli $ dan \\ tetap.";

    private final EventParticipantController controller = new EventParticipantController();
    private final EventParticipantRepository participants = mock(EventParticipantRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final SecurityHelper security = spy(new SecurityHelper());
    private final AuditLogService audit = mock(AuditLogService.class);
    private final AppUser owner = user("andira", "Andira", Role.MANAGER, EVENT_ID);
    private final EventParticipant own = participant(11L, EVENT_ID, "[PIC: Andira] " + NOTES);

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(controller, "eventParticipantRepository", participants);
        ReflectionTestUtils.setField(controller, "userRepository", users);
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "auditLogService", audit);
        doReturn(owner).when(security).getAuthenticatedUser("owner");
        when(participants.findById(11L)).thenReturn(Optional.of(own));
        when(participants.save(any(EventParticipant.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void managerReleasesOwnPicMarkerAndKeepsNotesAndStatus() {
        own.setNotes("[PIC: Andira] [pic: ] " + NOTES);
        var request = request(11L);
        request.setReleasePic(true);

        assertResult(controller.bulkUpdateParticipants(request, "owner"), 1, 0);
        assertEquals(NOTES, own.getNotes());
        assertEquals("approve", own.getPreEventApprovalStatus());
        assertEquals("CONTACTED", own.getCallStatus());
        var inOrder = inOrder(participants);
        inOrder.verify(participants).lockParticipantIds(List.of(11L), false, List.of(EVENT_ID));
        inOrder.verify(participants).findById(11L);
        inOrder.verify(participants).save(own);
        verify(audit).recordUserAction(eq(owner), eq("EVENT_PARTICIPANT"), eq("BULK_UPDATE"), eq(EVENT_ID),
                anyString(), contains("Lepas PIC"));
    }

    @Test
    void managerTransfersDirectlyToEligibleCanonicalNameAndLosesOwnership() {
        when(users.findAll()).thenReturn(List.of(user("nabi", "Nabi $1\\QA", Role.MANAGER, EVENT_ID)));
        var request = request(11L);
        request.setPicName(" nABi ");

        assertResult(controller.bulkUpdateParticipants(request, "owner"), 1, 0);
        assertEquals("[PIC: Nabi $1\\QA] " + NOTES, own.getNotes());
        var release = request(11L);
        release.setReleasePic(true);
        assertResult(controller.bulkUpdateParticipants(release, "owner"), 0, 1);
        assertEquals("[PIC: Nabi $1\\QA] " + NOTES, own.getNotes());
        verify(participants, times(1)).save(own);
    }

    @Test
    void releaseStillChecksOwnershipEventAccessAndRole() {
        var anotherPic = participant(12L, EVENT_ID, "[PIC: Elita] " + NOTES);
        var otherEvent = participant(13L, 99L, "[PIC: Andira] " + NOTES);
        when(participants.findById(12L)).thenReturn(Optional.of(anotherPic));
        when(participants.findById(13L)).thenReturn(Optional.of(otherEvent));
        doReturn(user("viewer", "Viewer", Role.USER, EVENT_ID)).when(security).getAuthenticatedUser("viewer");
        var request = request(12L, 13L);
        request.setReleasePic(true);

        assertResult(controller.bulkUpdateParticipants(request, "owner"), 0, 2);
        assertEquals(403, controller.bulkUpdateParticipants(request, "viewer").getStatusCode().value());
        assertEquals("[PIC: Elita] " + NOTES, anotherPic.getNotes());
        assertEquals("[PIC: Andira] " + NOTES, otherEvent.getNotes());
        verify(participants, never()).save(any());
    }

    @Test
    void namedTransferRejectsViewerMissingMembershipAndAmbiguousTargetsBeforeWrites() {
        when(users.findAll()).thenReturn(List.of(
                user("viewer", "Viewer", Role.USER, EVENT_ID),
                user("elita", "Elita", Role.MANAGER, 99L),
                user("candidate-a", "Shared Name", Role.MANAGER, EVENT_ID),
                user("candidate-b", "Shared Name", Role.MANAGER, EVENT_ID)));
        for (String name : List.of("viewer", "Elita", "Shared Name", "candidate-a")) {
            var request = request(11L);
            request.setPicName(name);
            assertEquals(400, controller.bulkUpdateParticipants(request, "owner").getStatusCode().value());
        }
        assertEquals("[PIC: Andira] " + NOTES, own.getNotes());
        verify(participants, never()).save(any());
    }

    @Test
    void legacyReleaseClearsTagAndConflictingExplicitReleaseFails() {
        var request = request(11L);
        request.setReleasePic(true);
        request.setPicName("Nabi");
        assertEquals(400, controller.bulkUpdateParticipants(request, "owner").getStatusCode().value());
        assertEquals("[PIC: Andira] " + NOTES, own.getNotes());

        request.setReleasePic(false);
        request.setPicName(" Not Set ");
        assertResult(controller.bulkUpdateParticipants(request, "owner"), 1, 0);
        assertEquals(NOTES, own.getNotes());
        verifyNoInteractions(users);
    }

    private AppUser user(String username, String name, Role role, long eventId) {
        return AppUser.builder().username(username).fullName(name).roles(Set.of(role)).allowedEventIds(Set.of(eventId)).build();
    }

    private EventParticipant participant(long id, long eventId, String notes) {
        return EventParticipant.builder().id(id).event(Event.builder().id(eventId).name("Event fixture").build())
                .notes(notes).preEventApprovalStatus("approve").callStatus("CONTACTED").build();
    }

    private EventParticipantController.BulkUpdateRequest request(Long... ids) {
        var request = new EventParticipantController.BulkUpdateRequest();
        request.setParticipantIds(List.of(ids));
        return request;
    }

    private void assertResult(ResponseEntity<?> response, int updated, int skipped) {
        assertEquals(200, response.getStatusCode().value());
        var body = assertInstanceOf(Map.class, response.getBody());
        assertEquals(updated, body.get("updatedCount"));
        assertEquals(skipped, body.get("skippedCount"));
    }
}
