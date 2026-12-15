package com.crm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.crm.domain.EmsSource;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.Event;
import com.crm.domain.Company;
import com.crm.domain.Database;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.EventParticipant;
import com.crm.domain.EventParticipantActivity;
import com.crm.repository.*;
import liquibase.changelog.ChangeLogParameters;
import liquibase.database.core.PostgresDatabase;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.ClassLoaderResourceAccessor;
import liquibase.sqlgenerator.SqlGeneratorFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class EmsServiceRoutingTest {
    private final EmsService service = new EmsService();
    private final EmsV2Client v2 = mock(EmsV2Client.class);
    private final EventParticipantRepository participants = mock(EventParticipantRepository.class);
    private final DatabaseRepository databases = mock(DatabaseRepository.class);
    private final DatabaseEmailRepository emails = mock(DatabaseEmailRepository.class);
    private final CompanyRepository companies = mock(CompanyRepository.class);
    private final EventParticipantActivityRepository activities = mock(EventParticipantActivityRepository.class);
    private MockRestServiceServer legacy;

    @BeforeEach void setup() {
        var rest = new RestTemplate();
        legacy = MockRestServiceServer.bindTo(rest).ignoreExpectOrder(true).build();
        ReflectionTestUtils.setField(service, "restTemplate", rest);
        ReflectionTestUtils.setField(service, "emsApiUrl", "https://legacy.invalid");
        ReflectionTestUtils.setField(service, "emsAdminEmail", "fixture@example.invalid");
        ReflectionTestUtils.setField(service, "emsAdminPassword", "fixture-only");
        ReflectionTestUtils.setField(service, "emsV2Client", v2);
        ReflectionTestUtils.setField(service, "eventParticipantRepository", participants);
        ReflectionTestUtils.setField(service, "databaseRepository", databases);
        EmsReaderFixture.use(service, databases, List.of());
        ReflectionTestUtils.setField(service, "databaseEmailRepository", emails);
        ReflectionTestUtils.setField(service, "companyRepository", companies);
        ReflectionTestUtils.setField(service, "eventParticipantActivityRepository", activities);
    }

    @Test void disabledIntegrationStopsBothEmsSourcesBeforeNetworkOrCrmAccess() {
        ReflectionTestUtils.setField(service, "emsIntegrationEnabled", false);
        for (EmsSource source : EmsSource.values()) {
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getUpcomingEvents(source)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getEventParticipants(42L, source)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.syncParticipantsForEvent(Event.builder().id(1L).emsEventId(42L).emsSource(source).build(), "fixture")).getStatusCode());
        }
        legacy.verify();
        verifyNoInteractions(v2, participants, databases, emails, companies, activities);
    }

    @Test void releaseChangelogIncludesCurrentEmsSourceAndTagtogConnector() throws Exception {
        String path = "db/changelog/db.changelog-master.yaml";
        try (var resources = new ClassLoaderResourceAccessor()) {
            var log = ChangeLogParserFactory.getInstance().getParser(path, resources)
                    .parse(path, new ChangeLogParameters(), resources);
            assertEquals(1, log.getChangeSets().stream().filter(change -> change.getId().equals("add-ems-source-to-events")).count());
            for (String migration : List.of("changelog-crm-tagtog-sso.yml", "changelog-crm-project-connector.yml",
                    "changelog-crm-source-registration-time.yml")) {
                assertTrue(log.getChangeSets().stream().anyMatch(change -> change.getFilePath().endsWith(migration)), migration);
            }
        }
    }

    @Test void tagtogModeStopsEveryLegacyListPreviewAndSyncEvenIfStandaloneFlagWasEnabled() {
        var central = new com.crm.tagtog.TagtogProperties();
        central.enabled = true;
        ReflectionTestUtils.setField(service, "tagtogConfig", central);
        ReflectionTestUtils.setField(service, "emsIntegrationEnabled", true);
        for (EmsSource source : EmsSource.values()) {
            var event = Event.builder().id(1L).emsEventId(42L).emsSource(source)
                    .syncDestination(DatabaseDestination.PARTICIPANT).build();
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getUpcomingEvents(source)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getEventParticipants(42L, source)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.previewParticipantsForEvent(event)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.syncParticipantsForEvent(event, "unused-preview")).getStatusCode());
        }
        legacy.verify();
        verifyNoInteractions(v2, participants, databases, emails, companies, activities);
    }

    @Test void missingStandaloneLegacySettingsRejectBeforeNetworkOrCrmAccess() {
        for (String field : List.of("emsApiUrl", "emsAdminEmail", "emsAdminPassword")) {
            Object previous = ReflectionTestUtils.getField(service, field);
            for (String missing : new String[]{null, "", "   "}) {
                ReflectionTestUtils.setField(service, field, missing);
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                        () -> service.getUpcomingEvents(EmsSource.LEGACY)).getStatusCode());
                assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                        () -> service.getEventParticipants(42L, EmsSource.LEGACY)).getStatusCode());
            }
            ReflectionTestUtils.setField(service, field, previous);
        }
        legacy.verify();
        verifyNoInteractions(v2, participants, databases, emails, companies, activities);
    }

    @Test void invalidStandaloneLegacyUrlCannotSendCredentialsOrRequests() {
        for (String url : List.of("not-a-url", "ftp://legacy.invalid", "https://user:fixture@legacy.invalid",
                "https://legacy.invalid?fixture=value", "https://legacy.invalid#fragment")) {
            ReflectionTestUtils.setField(service, "emsApiUrl", url);
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getUpcomingEvents(EmsSource.LEGACY)).getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ResponseStatusException.class,
                    () -> service.getEventParticipants(42L, EmsSource.LEGACY)).getStatusCode());
        }
        legacy.verify();
        verifyNoInteractions(v2, participants, databases, emails, companies, activities);
    }

    @Test void standaloneV2DoesNotRequireLegacyCredentials() {
        ReflectionTestUtils.setField(service, "emsApiUrl", "");
        ReflectionTestUtils.setField(service, "emsAdminEmail", "");
        ReflectionTestUtils.setField(service, "emsAdminPassword", "");
        List<Map<String, Object>> events = List.of(Map.of("id", 42L));
        when(v2.getEvents()).thenReturn(events);
        when(v2.getEventParticipants(42L)).thenReturn(events);
        assertSame(events, service.getUpcomingEvents(EmsSource.V2));
        assertSame(events, service.getEventParticipants(42L, EmsSource.V2));
        legacy.verify();
        verifyNoInteractions(participants, databases, emails, companies, activities);
    }

    @Test void originalOverloadsExplicitLegacyAndNullSourceUseOnlyTheLegacyTransport() {
        expectLegacyLogin(6);
        expectLegacyGet("/api/admin/v1/events_upcoming", 3, "[{\"id\":42}]");
        expectLegacyGet("/api/admin/v1/events/42/registers", 3, "[{\"id\":43}]");
        var expectedEvents = List.of(Map.of("id", 42));
        var expectedParticipants = List.of(Map.of("id", 43));

        assertEquals(expectedEvents, service.getUpcomingEvents());
        assertEquals(expectedEvents, service.getUpcomingEvents(EmsSource.LEGACY));
        assertEquals(expectedEvents, service.getUpcomingEvents(null));
        assertEquals(expectedParticipants, service.getEventParticipants(42L));
        assertEquals(expectedParticipants, service.getEventParticipants(42L, EmsSource.LEGACY));
        assertEquals(expectedParticipants, service.getEventParticipants(42L, null));

        legacy.verify();
        verifyNoInteractions(v2, participants, databases, emails, companies, activities);
    }

    @Test void missingLegacyCredentialsFailBeforeHttpOrCrmWritesWithoutDisablingV2() {
        for (String[] credentials : new String[][] { {null, "fixture-only"}, {" ", "fixture-only"},
                {"fixture@example.invalid", null}, {"fixture@example.invalid", " "} }) {
            ReflectionTestUtils.setField(service, "emsAdminEmail", credentials[0]);
            ReflectionTestUtils.setField(service, "emsAdminPassword", credentials[1]);
            var eventsFailure = assertThrows(ResponseStatusException.class, service::getUpcomingEvents);
            var participantsFailure = assertThrows(ResponseStatusException.class, () -> service.getEventParticipants(42L));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, eventsFailure.getStatusCode());
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, participantsFailure.getStatusCode());
            assertEquals("Konfigurasi login EMS lama belum lengkap. Isi EMS_ADMIN_EMAIL dan EMS_ADMIN_PASSWORD di server.",
                    eventsFailure.getReason());
            assertEquals(eventsFailure.getReason(), participantsFailure.getReason());
        }
        when(v2.getEvents()).thenReturn(List.of());
        when(v2.getEventParticipants(42L)).thenReturn(List.of());
        assertEquals(List.of(), service.getUpcomingEvents(EmsSource.V2));
        assertEquals(List.of(), service.getEventParticipants(42L, EmsSource.V2));
        legacy.verify();
        verifyNoInteractions(participants, databases, emails, companies, activities);
    }

    @Test void v2UsesTheDedicatedClientAndPropagatesFailuresBeforeAnyCrmWrites() {
        List<Map<String, Object>> result = List.of(Map.of("id", 42L));
        when(v2.getEvents()).thenReturn(result);
        when(v2.getEventParticipants(42L)).thenReturn(result);
        assertSame(result, service.getUpcomingEvents(EmsSource.V2));
        assertSame(result, service.getEventParticipants(42L, EmsSource.V2));
        var failure = new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Fixture gateway failure");
        when(v2.getEvents()).thenThrow(failure);
        when(v2.getEventParticipants(42L)).thenThrow(failure);
        assertSame(failure, assertThrows(ResponseStatusException.class, () -> service.getUpcomingEvents(EmsSource.V2)));
        assertSame(failure, assertThrows(ResponseStatusException.class, () -> service.getEventParticipants(42L, EmsSource.V2)));
        assertSame(failure, assertThrows(ResponseStatusException.class, () -> sync(
                Event.builder().syncDestination(DatabaseDestination.COMPANY).id(1L).emsEventId(42L).emsSource(EmsSource.V2).build())));
        legacy.verify();
        verifyNoInteractions(participants, databases, emails, companies, activities);
    }

    @Test void syncUsesEachRecordsSourceAndItsCrmIdWhenLegacyAndV2ExternalIdsMatch() {
        expectLegacyLogin(2);
        expectLegacyGet("/api/admin/v1/events/42/registers", 2, "[]");
        when(v2.getEventParticipants(42L)).thenReturn(List.of());
        assertEquals(0, sync(Event.builder().syncDestination(DatabaseDestination.COMPANY).id(1L).emsEventId(42L).build()));
        assertEquals(0, sync(Event.builder().syncDestination(DatabaseDestination.COMPANY).id(2L).emsEventId(42L).emsSource(EmsSource.V2).build()));
        legacy.verify();
        verify(v2, times(2)).getEventParticipants(42L);
        verify(participants, times(3)).findByEventId(1L);
        verify(participants, times(3)).findByEventId(2L);
        verify(databases, never()).findAll();
        verify(databases, times(2)).flush();
        verifyNoMoreInteractions(v2, participants, databases);
        verifyNoInteractions(emails, companies, activities);
    }

    @Test void repeatedCorporateRegistrationInOneBatchReusesTheNewContactAndParticipant() {
        var event = Event.builder().syncDestination(DatabaseDestination.COMPANY).id(1L).emsEventId(42L).emsSource(EmsSource.V2).build();
        var company = Company.builder().id(50L).name("Fixture Company").industry("Technology").build();
        Map<String, Object> registration = Map.of("id", 70L, "status", "ACCEPTED", "created_at", "2026-10-22T03:04:05Z",
                "registration_code", "FIXTURE", "user_profile", Map.of(
                        "registered_name", "Fixture", "registered_last_name", "Contact",
                        "registered_email", "team@corp.example", "phone", "0800000000",
                        "company", "Fixture Company", "position", "Staff", "salutation", "Ms"));
        when(v2.getEventParticipants(42L)).thenReturn(List.of(registration, registration));
        when(companies.findByNameIgnoreCase("Fixture Company")).thenReturn(Optional.of(company));
        // This repository result is intentionally immutable; the service owns its mutable batch cache.
        when(participants.findByEventId(1L)).thenReturn(List.of());
        var createdDatabases = new ArrayList<Database>();
        var savedEmails = new HashMap<Long, DatabaseEmail>();
        var savedParticipants = new HashMap<Long, EventParticipant>();
        var savedActivities = new HashMap<Long, EventParticipantActivity>();
        var createdParticipants = new AtomicInteger();
        when(databases.save(any())).thenAnswer(invocation -> {
            Database database = invocation.getArgument(0);
            if (database.getId() == null) {
                database.setId(101L + createdDatabases.size());
                createdDatabases.add(database);
            }
            return database;
        });
        when(emails.existsByDatabaseIdAndEmailIgnoreCase(anyLong(), anyString())).thenAnswer(invocation -> {
            DatabaseEmail email = savedEmails.get(invocation.getArgument(0, Long.class));
            return email != null && email.getEmail().equalsIgnoreCase(invocation.getArgument(1, String.class));
        });
        when(emails.save(any())).thenAnswer(invocation -> {
            DatabaseEmail email = invocation.getArgument(0);
            email.setId(301L + savedEmails.size());
            savedEmails.put(email.getDatabase().getId(), email);
            return email;
        });
        when(participants.findByEventIdAndDatabaseId(eq(1L), anyLong())).thenAnswer(invocation ->
                Optional.ofNullable(savedParticipants.get(invocation.getArgument(1, Long.class))));
        when(participants.save(any())).thenAnswer(invocation -> {
            EventParticipant participant = invocation.getArgument(0);
            if (participant.getId() == null) participant.setId(200L + createdParticipants.incrementAndGet());
            savedParticipants.put(participant.getDatabase().getId(), participant);
            return participant;
        });
        when(activities.save(any())).thenAnswer(invocation -> {
            EventParticipantActivity activity = invocation.getArgument(0);
            savedActivities.put(activity.getEventParticipant().getId(), activity);
            return activity;
        });
        when(activities.findByEventParticipantIdOrderByCreatedAtDesc(anyLong())).thenAnswer(invocation -> {
            var activity = savedActivities.get(invocation.getArgument(0, Long.class));
            return activity == null ? List.of() : List.of(activity);
        });

        assertEquals(2, sync(event));

        assertEquals(1, createdDatabases.size());
        assertEquals(1, createdParticipants.get());
        assertEquals(1, savedParticipants.size());
        Database database = createdDatabases.get(0);
        EventParticipant participant = savedParticipants.get(database.getId());
        assertSame(database, participant.getDatabase());
        assertSame(database, savedEmails.get(database.getId()).getDatabase());
        assertSame(company, database.getCompany());
        assertSame(event, participant.getEvent());
        assertEquals("approve", participant.getEmsApprovalStatus());
        assertEquals("approve", participant.getPreEventApprovalStatus());
        assertEquals(LocalDateTime.of(2026, 10, 22, 10, 4, 5), participant.getCreatedAt());
        assertEquals(participant.getCreatedAt(), participant.getRequestedAt());
        verify(databases, atLeastOnce()).save(database);
        verify(emails).save(any(DatabaseEmail.class));
        verify(participants, times(2)).save(participant);
        verify(activities).save(any(EventParticipantActivity.class));
        verify(emails, never()).findAllByEmailIgnoreCase(anyString());
        legacy.verify();
    }

    @Test void v2ResyncPreservesRawIndustryOnAnExistingCompanyContact() throws Exception {
        assertCompanyIndustryAfterSync(EmsSource.V2, "technology", "technology", "technology");
    }

    @Test void v2ResyncPreservesAnExistingHumanIndustry() throws Exception {
        assertCompanyIndustryAfterSync(EmsSource.V2, "Technology Services", "technology", "Technology Services");
    }

    @Test void v2ResyncRequiresRawValueProvenanceToReplaceExistingIndustry() throws Exception {
        assertCompanyIndustryAfterSync(EmsSource.V2, "technology", null, "technology");
    }

    @Test void legacyResyncCannotUseV2IndustryRepairMetadata() throws Exception {
        assertCompanyIndustryAfterSync(EmsSource.LEGACY, "technology", "technology", "technology");
    }

    @Test void existingCompanyMasterIsPreservedEvenWhenItsIndustryIsEmpty() throws Exception {
        assertCompanyIndustryAfterSync(EmsSource.V2, "", "technology", "");
    }

    private int sync(Event event) {
        Map<String, Object> preview = service.previewParticipantsForEvent(event);
        return ((Number) service.syncParticipantsForEvent(event, (String) preview.get("previewToken")).get("count")).intValue();
    }

    private void assertCompanyIndustryAfterSync(EmsSource source, String current, String raw, String expected) throws Exception {
        var event = Event.builder().syncDestination(DatabaseDestination.COMPANY).id(1L).emsEventId(42L).emsSource(source).build();
        var company = Company.builder().id(50L).name("Fixture Company").industry(current).build();
        var database = Database.builder().id(101L).firstName("Fixture").lastName("Contact").company(company).build();
        var participant = EventParticipant.builder().id(201L).database(database).event(event).build();
        Map<String, Object> profile = new HashMap<>(Map.of("registered_name", "Fixture", "registered_last_name", "Contact",
                "company", "Fixture Company", "industry", "Technology", "registered_email", "member@fixture.example"));
        if (raw != null) profile.put("ems_v2_industry_raw", raw);
        List<Map<String, Object>> rows = List.of(Map.of("id", 70L, "user_profile", profile));
        if (source == EmsSource.V2) {
            when(v2.getEventParticipants(42L)).thenReturn(rows);
        } else {
            expectLegacyLogin(4);
            expectLegacyGet("/api/admin/v1/events/42/registers", 4, new ObjectMapper().writeValueAsString(rows));
        }
        when(companies.findByNameIgnoreCase("Fixture Company")).thenReturn(Optional.of(company));
        when(companies.save(company)).thenReturn(company);
        database.setEmails(new ArrayList<>(List.of(DatabaseEmail.builder().email("member@fixture.example").isCorporate(true).build())));
        EmsReaderFixture.use(service, databases, List.of(database));
        when(emails.existsByDatabaseIdAndEmailIgnoreCase(101L, "member@fixture.example")).thenReturn(true);
        when(participants.findByEventId(1L)).thenReturn(List.of(participant));
        when(participants.findByEventIdAndDatabaseId(1L, 101L)).thenReturn(Optional.of(participant));
        when(activities.findByEventParticipantIdOrderByCreatedAtDesc(201L))
                .thenReturn(List.of(EventParticipantActivity.builder().id(301L).build()));

        assertEquals(1, sync(event));
        assertEquals(expected, company.getIndustry());
        assertEquals(1, sync(event));
        assertEquals(expected, company.getIndustry());
        verify(companies, times(current.equals(expected) ? 0 : 1)).save(company);
        verify(databases, never()).save(any());
        verify(activities, never()).save(any());
        legacy.verify();
    }

    @Test void v2InstantsUseJakartaTimeWhileLegacyTimestampsRetainTheirExistingInterpretation() {
        String timestamp = "2026-10-22T03:04:05Z";
        assertEquals(LocalDateTime.of(2026, 10, 22, 10, 4, 5),
                ReflectionTestUtils.invokeMethod(service, "parseEmsDateTime", timestamp, EmsSource.V2));
        assertEquals(LocalDateTime.of(2026, 10, 22, 3, 4, 5),
                ReflectionTestUtils.invokeMethod(service, "parseEmsDateTime", timestamp, EmsSource.LEGACY));
        assertEquals(LocalDateTime.of(2026, 10, 22, 3, 4, 5),
                ReflectionTestUtils.invokeMethod(service, "parseEmsDateTime", timestamp, (EmsSource) null));
    }

    @Test void migrationAddsNullableLegacySourceWithoutRewritingEmsIdsOrParticipants() throws Exception {
        String master = "db/changelog/db.changelog-master.yaml";
        try (var resources = new ClassLoaderResourceAccessor()) {
            var log = ChangeLogParserFactory.getInstance().getParser(master, resources)
                    .parse(master, new ChangeLogParameters(), resources);
            var changes = log.getChangeSets().stream().filter(change -> change.getId().equals("add-ems-source-to-events")).toList();
            assertEquals(1, changes.size());
            var database = new PostgresDatabase();
            var sql = new StringBuilder();
            for (var change : changes.get(0).getChanges()) {
                for (var statement : change.generateStatements(database)) {
                    for (var generated : SqlGeneratorFactory.getInstance().generateSql(statement, database)) {
                        sql.append(generated.toSql()).append(';');
                    }
                }
            }
            String migration = sql.toString().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
            assertTrue(migration.contains("ems_source varchar(16)"));
            assertTrue(migration.contains("default 'legacy'"));
            assertTrue(migration.contains("set ems_source = 'legacy'"));
            assertTrue(migration.contains("where ems_source is null"));
            assertFalse(migration.contains("not null"));
            assertFalse(migration.contains("ems_event_id"));
            assertFalse(migration.contains("event_participants"));
            assertFalse(migration.contains("delete "));
            assertFalse(migration.contains("drop "));
        }
    }

    private void expectLegacyLogin(int times) {
        legacy.expect(ExpectedCount.times(times), requestTo("https://legacy.invalid/api/admin/v1/login"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"data\":{\"access_token\":\"fixture-token\"}}", MediaType.APPLICATION_JSON));
    }

    private void expectLegacyGet(String route, int times, String data) {
        legacy.expect(ExpectedCount.times(times), requestTo("https://legacy.invalid" + route))
                .andExpect(method(HttpMethod.GET)).andExpect(header("Authorization", "Bearer fixture-token"))
                .andRespond(withSuccess("{\"data\":" + data + "}", MediaType.APPLICATION_JSON));
    }
}
