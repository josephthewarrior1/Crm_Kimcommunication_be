package com.crm.service;

import com.crm.domain.*;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmsContactIndexTest {
    private final EmsService service = new EmsService();
    private final DatabaseRepository databases = mock(DatabaseRepository.class);
    private final Event event = Event.builder().id(7L).emsEventId(8L).emsSource(EmsSource.TAGTOG)
            .syncDestination(DatabaseDestination.COMPANY).build();

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(service, "databaseRepository", databases);
        ReflectionTestUtils.setField(service, "eventParticipantRepository", mock(EventParticipantRepository.class));
    }

    @Test void mixedKeysKeepAllConflictsOnceInRepositoryOrderWithinDestination() {
        Database phone = contact(90, "other@example.invalid");
        phone.setMobilePhone("081100000001; 081100000002");
        phone.setNormalizedPhone("6281100000002");
        Database excluded = contact(60, "user@example.invalid");
        excluded.setDatabaseDestination(DatabaseDestination.PARTICIPANT);
        Database email = contact(10, " USER@example.invalid ");
        email.getEmails().add(DatabaseEmail.builder().email("user@example.invalid").build());
        Database legacyPhone = contact(20, "legacy@example.invalid");
        legacyPhone.setNormalizedPhone("6281100000001");
        EmsReaderFixture.use(service, databases, List.of(phone, excluded, email, legacyPhone));

        var preview = service.previewOfficeParticipants(event,
                List.of(row("user@example.invalid", "+62 811 0000 0001, 081100000002")));

        Map<?, ?> detail = (Map<?, ?>) ((List<?>) preview.get("rows")).get(0);
        assertEquals("REJECTED", detail.get("status"));
        assertTrue(detail.get("message").toString().contains("pemilik profil yang berbeda"));
        List<?> matches = (List<?>) detail.get("crmMatches");
        assertEquals(List.of(90L, 10L, 20L), matches.stream().map(m -> ((Map<?, ?>) m).get("databaseId")).toList());
        assertEquals(List.of(List.of("phone"), List.of("email"), List.of("phone")),
                matches.stream().map(m -> ((Map<?, ?>) m).get("matchedBy")).toList());
    }

    @Test void preservesDistinctUnicodeAndWhitespaceRulesForEmailOwnership() {
        Database owner = contact(5, " \u0130@example.invalid ");
        owner.getEmails().add(DatabaseEmail.builder().email(" Shared@example.invalid ").emailType("company").build());
        EmsContactIndex index = new EmsContactIndex(List.of(owner));
        assertEquals(List.of(owner), index.candidates("i\u0307@example.invalid", Set.of()));
        assertTrue(index.candidates("i@example.invalid", Set.of()).isEmpty());
        assertEquals(List.of(owner), index.emailOwnersIgnoringCase("i@example.invalid"));
        assertTrue(index.hasCompanyAddress(" shared@example.invalid "));
        assertFalse(index.hasCompanyAddress("shared@example.invalid"));
    }

    @Test void confirmRebuildsFromCurrentContactsAndRejectsStalePreviewWithoutWrites() {
        Database owner = contact(3, "old@example.invalid");
        EmsReaderFixture.use(service, databases, List.of(owner));
        var registrations = List.of(row("new@example.invalid", "081100000003"));
        var preview = service.previewOfficeParticipants(event, registrations);
        assertEquals(1, preview.get("newCount"));
        owner.setNormalizedPhone("6281100000003");
        var error = assertThrows(ResponseStatusException.class, () -> service.syncOfficeParticipants(
                event, registrations, (String) preview.get("previewToken")));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(1, service.previewOfficeParticipants(event, registrations).get("existingCount"));
        verify(databases, never()).save(any());
        verify(databases, never()).flush();
    }

    @Test void unrelatedProfilesAreReadOnlyForIndexAndFingerprintAcrossManyRows() {
        Database unrelated = spy(contact(9, "other@example.invalid"));
        EmsReaderFixture.use(service, databases, List.of(unrelated));
        var registrations = IntStream.range(0, 100).mapToObj(i -> row("user" + i + "@example.invalid", "")).toList();
        assertEquals(100, service.previewOfficeParticipants(event, registrations).get("newCount"));
        verify(databases, never()).findAll();
        verify(databases, never()).findSearchDetailsByIdIn(anyList());
        verify(unrelated, atMost(3)).getMobilePhone();
        verify(unrelated, atMost(3)).getNormalizedPhone();
        verify(unrelated, atMost(4)).getEmails();
    }

    private static Database contact(long id, String email) {
        return Database.builder().id(id).firstName("Test").isActive(true).databaseDestination(DatabaseDestination.COMPANY)
                .emails(new ArrayList<>(List.of(DatabaseEmail.builder().email(email).build()))).build();
    }

    private static Map<String, Object> row(String email, String phone) {
        return Map.of("user_profile", Map.of("registered_name", "Test", "registered_email", email, "phone", phone));
    }
}
