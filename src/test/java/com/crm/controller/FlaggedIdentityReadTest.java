package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.FlagReason;
import com.crm.domain.FlagStatus;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.Role;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.FlaggedIdentityRepository;
import com.crm.service.SecurityHelper;
import com.crm.service.SuspiciousIdentityService;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import com.crm.repository.FlaggedIdentityRepository.StatusCount;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class FlaggedIdentityReadTest {
    private final FlaggedIdentityController controller = new FlaggedIdentityController();
    private final FlaggedIdentityRepository flags = mock(FlaggedIdentityRepository.class);
    private final DatabaseRepository databases = mock(DatabaseRepository.class);
    private final FlaggedIdentity confirmed = FlaggedIdentity.builder().id(17L).status(FlagStatus.confirmed)
            .flagReason(FlagReason.duplicate_email).emailUsed("participant@example.invalid").build();
    private final Database matchingContact = Database.builder().id(80L).isActive(true)
            .databaseDestination(DatabaseDestination.COMPANY)
            .emails(List.of(DatabaseEmail.builder().email("participant@example.invalid").build())).build();

    private final SecurityHelper security = mock(SecurityHelper.class);

    @BeforeEach void configure() {
        when(security.getAuthenticatedUser("actor")).thenReturn(AppUser.builder().id(7L).build());
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "flaggedIdentityRepository", flags);
        ReflectionTestUtils.setField(controller, "databaseRepository", databases);
        ReflectionTestUtils.setField(controller, "suspiciousIdentityService", new SuspiciousIdentityService());
    }

    @Test void listFiltersPersistedFlagsWithoutLinkingExistingContacts() {
        var page = PageRequest.of(0, 10);
        when(flags.pageIds("example", "confirmed", "duplicate_email", page))
                .thenReturn(new PageImpl<>(List.of(confirmed.getId()), page, 1));
        when(flags.pageDetails(List.of(confirmed.getId()))).thenReturn(List.of(confirmed));
        when(flags.statusCounts()).thenReturn(List.of(new StatusCount(FlagStatus.suspected, 1),
                new StatusCount(FlagStatus.confirmed, 1)));
        var response = controller.getFlaggedIdentitiesList("Example", "confirmed", "DUPLICATE_EMAIL", 1, 10, "actor");

        assertEquals(200, response.getStatusCode().value());
        var body = (Map<?, ?>) response.getBody();
        assertEquals(List.of(confirmed), body.get("items"));
        assertEquals(1L, body.get("total"));
        assertEquals(Map.of("all", 2L, "suspected", 1L, "confirmed", 1L, "cleared", 0L), body.get("counts"));
        assertNull(confirmed.getDatabase());
        assertTrue(matchingContact.getIsActive());
        verify(flags).pageIds("example", "confirmed", "duplicate_email", page);
        verify(flags).pageDetails(List.of(confirmed.getId()));
        verify(flags).statusCounts();
        verifyNoMoreInteractions(flags);
        verifyNoInteractions(databases);
    }

    @Test void snapshotAndOptionsOnlyReadPersistedFlagsAndStatusChoices() {
        var cleared = FlaggedIdentity.builder().id(21L).status(FlagStatus.cleared).build();
        when(flags.findSnapshot()).thenReturn(List.of(confirmed, cleared));

        var snapshot = controller.getFlaggedIdentitySnapshot("actor");
        var options = controller.getFlaggedIdentityFilterOptions("actor");

        assertEquals(200, snapshot.getStatusCode().value());
        assertEquals(List.of(confirmed, cleared), snapshot.getBody());
        assertEquals(200, options.getStatusCode().value());
        assertTrue(((List<?>) ((Map<?, ?>) options.getBody()).get("statuses"))
                .containsAll(List.of("suspected", "confirmed", "cleared")));
        verify(flags).findSnapshot();
        verifyNoMoreInteractions(flags);
        verifyNoInteractions(databases);
    }

    @Test void unauthenticatedReadDoesNotTouchRepositories() {
        assertEquals(401, controller.getFlaggedIdentitySnapshot(null).getStatusCode().value());
        assertEquals(401, controller.getFlaggedIdentitiesList(null, null, null, 1, 10, null).getStatusCode().value());
        assertEquals(401, controller.getFlaggedIdentityFilterOptions(null).getStatusCode().value());
        assertEquals(401, controller.profileChoices("", 1, null).getStatusCode().value());
        assertEquals(403, controller.profileChoices("", 1, "actor").getStatusCode().value());
        verifyNoInteractions(flags, databases);
    }

    @Test void legacyRootStillLinksAndAppliesConfirmedStatusForAuthorizedCaller() {
        when(flags.findAll()).thenReturn(List.of(confirmed));
        when(databases.firstFlagMatchId("COMPANY", "", "participant@example.invalid")).thenReturn(Optional.of(80L));
        when(databases.findById(80L)).thenReturn(Optional.of(matchingContact));

        assertEquals(200, controller.getAllFlaggedIdentities("actor").getStatusCode().value());

        assertSame(matchingContact, confirmed.getDatabase());
        assertFalse(matchingContact.getIsActive());
        verify(flags, times(2)).findAll();
        verify(flags).save(confirmed);
        verify(databases).firstFlagMatchId("COMPANY", "", "participant@example.invalid");
        verify(databases).findById(80L);
        verifyNoMoreInteractions(databases);
    }

    @Test void manualFlagResolvesOneProfileWithoutLoadingWholeDirectory() {
        var actor = security.getAuthenticatedUser("actor");
        when(security.hasAnyRole(actor, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        var manual = FlaggedIdentity.builder().status(FlagStatus.confirmed)
                .phoneUsed("+62 812-000").emailUsed("  Participant@EXAMPLE.invalid  ").build();
        when(flags.save(manual)).thenReturn(manual);
        when(databases.firstFlagMatchId("COMPANY", "812000", "participant@example.invalid")).thenReturn(Optional.of(80L));
        when(databases.findById(80L)).thenReturn(Optional.of(matchingContact));

        assertEquals(200, controller.createFlaggedIdentity(manual, "actor").getStatusCode().value());
        assertSame(matchingContact, manual.getDatabase());
        assertFalse(matchingContact.getIsActive());
        verify(databases).firstFlagMatchId("COMPANY", "812000", "participant@example.invalid");
        verify(databases).findById(80L);
        verifyNoMoreInteractions(databases);
    }

    @Test void noProfileLookupWhenThereIsNoIdentifier() {
        var actor = security.getAuthenticatedUser("actor");
        when(security.hasAnyRole(actor, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        var manual = FlaggedIdentity.builder().nameUsed("QA").status(FlagStatus.suspected)
                .phoneUsed("-").emailUsed(" ").build();
        when(flags.save(manual)).thenReturn(manual);
        assertEquals(200, controller.createFlaggedIdentity(manual, "actor").getStatusCode().value());
        assertNull(manual.getDatabase());
        verifyNoInteractions(databases);
    }
}
