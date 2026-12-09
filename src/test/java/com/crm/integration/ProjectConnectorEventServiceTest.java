package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogProperties;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProjectConnectorEventServiceTest {
    private JdbcTemplate jdbc;
    private ProjectConnectorConfig config;
    private ProjectConnectorEventService service;
    private AppUser actor;
    private Map<String, Object> binding;
    private boolean eventExists;
    private final ProjectConnectorConfig.Scope scope = new ProjectConnectorConfig.Scope(3,
            UUID.fromString("00000000-0000-4000-8000-000000000001"),
            UUID.fromString("00000000-0000-4000-8000-000000000002"),
            UUID.fromString("00000000-0000-4000-8000-000000000003"));

    @BeforeEach void setup() {
        jdbc = mock(JdbcTemplate.class);
        config = mock(ProjectConnectorConfig.class);
        when(config.scope()).thenReturn(scope);
        service = new ProjectConnectorEventService(jdbc, config, new TagtogProperties());
        actor = AppUser.builder().id(7L).roles(Set.of(Role.ADMIN)).build();
        eventExists = true;
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(call -> {
            String sql = call.getArgument(0);
            if (sql.equals("SELECT id FROM public.events WHERE id=?"))
                return eventExists ? List.of(Map.of("id", 18L)) : List.of();
            if (sql.contains("FROM public.tagtog_crm_project_links"))
                return binding == null ? List.of() : List.of(binding);
            throw new AssertionError("Unexpected database operation: " + sql);
        });
    }

    @AfterEach void allDatabaseOperationsAreReads() {
        assertTrue(mockingDetails(jdbc).getInvocations().stream()
                .allMatch(call -> call.getMethod().getName().equals("queryForList")),
                "Metadata context must not mutate records, append audit rows, or acquire write locks");
    }

    private Map<String, Object> linked() {
        var row = new LinkedHashMap<String, Object>();
        row.put("crm_dataset_id", scope.datasetId());
        row.put("pms_dataset_id", scope.pmsDatasetId());
        row.put("ems_dataset_id", scope.emsDatasetId());
        row.put("pms_project_id", 1650L);
        row.put("ems_event_id", 1L);
        row.put("version", 2L);
        row.put("updated_at", Timestamp.from(Instant.parse("2026-11-04T06:07:20.123456Z")));
        return row;
    }

    @Test void unlinkedExistingEventDoesNotInferOrCreateASource() {
        var context = service.context(18, actor);
        assertEquals(false, context.get("linked"));
        assertEquals(3L, context.get("companyId"));
        assertEquals(scope.datasetId(), context.get("datasetId"));
        assertEquals(18L, context.get("eventId"));
        assertNull(context.get("updatedAt"));
        assertFalse(context.containsKey("pmsProjectId"));
        assertFalse(context.containsKey("emsEventId"));
        assertEquals(true, context.get("canSync"));
        assertEquals(true, context.get("canBindSource"));
        verify(jdbc).queryForList(contains("WHERE company_id=? AND event_id=?"), eq(3L), eq(18L));
    }

    @Test void linkedContextExposesOnlyValidatedNativeReferencesAndCanonicalPgTimestamp() {
        binding = linked();
        var context = service.context(18, actor);
        assertEquals(true, context.get("linked"));
        assertEquals(1650L, context.get("pmsProjectId"));
        assertEquals(1L, context.get("emsEventId"));
        assertEquals(scope.pmsDatasetId(), context.get("pmsDatasetId"));
        assertEquals(scope.emsDatasetId(), context.get("emsDatasetId"));
        assertEquals(2L, context.get("version"));
        assertEquals("2026-11-04T06:07:20.123456Z", context.get("updatedAt"));
        assertFalse(context.containsKey("sourceHash"));
        assertFalse(context.containsKey("payloadHash"));
        assertFalse(context.containsKey("sourceSnapshot"));
    }

    @Test void offsetTimestampIsNormalizedToTheSameInstant() {
        binding = linked();
        binding.put("updated_at", OffsetDateTime.parse("2026-11-04T13:07:20.123456+07:00"));
        assertEquals("2026-11-04T06:07:20.123456Z", service.context(18, actor).get("updatedAt"));
    }

    @Test void managersAndViewersNeedTheExactNativeEventAssignment() {
        for (Role role : List.of(Role.MANAGER, Role.USER)) {
            actor.setRoles(Set.of(role));
            actor.setAllowedEventIds(Set.of(17L));
            assertEquals(403, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
            verifyNoInteractions(jdbc);
            actor.setAllowedEventIds(Set.of(18L));
            var context = service.context(18, actor);
            assertEquals(false, context.get("linked"));
            assertEquals(role == Role.MANAGER, context.get("canSync"));
            assertEquals(false, context.get("canBindSource"));
            clearInvocations(jdbc);
        }
    }

    @Test void missingEventIsRejectedEvenWhenNoLinkExists() {
        eventExists = false;
        assertEquals(404, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
        verify(jdbc, never()).queryForList(contains("FROM public.tagtog_crm_project_links"), any(Object[].class));
    }

    @Test void foreignOwnerScopeFailsBeforeEventOrLinkRead() {
        when(config.scope()).thenThrow(new TagtogException(503, "CONNECTOR_OWNER_MISMATCH", "Owner differs"));
        assertEquals(503, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
        assertEquals(503, assertThrows(TagtogException.class, () -> service.syncPics(18, actor)).status);
        verifyNoInteractions(jdbc);
    }

    @Test void assignedPicAndClientCannotEnumerateOtherAssignedIdentities() {
        actor.setAllowedEventIds(Set.of(18L));
        for (Role role : List.of(Role.MANAGER, Role.USER)) {
            actor.setRoles(Set.of(role));
            assertEquals(403, assertThrows(TagtogException.class, () -> service.syncPics(18, actor)).status);
        }
        assertEquals(401, assertThrows(TagtogException.class, () -> service.syncPics(18, null)).status);
        verifyNoInteractions(jdbc);
    }

    @Test void oldScopedConnectorDoesNotGainAdministrativeRosterAccess() {
        config.scoped = true;
        assertEquals(403, assertThrows(TagtogException.class, () -> service.syncPics(18, actor)).status);
        verifyNoInteractions(jdbc);
    }

    @Test void everyStoredDatasetMustMatchTheTrustedCompanyConfiguration() {
        for (String field : List.of("crm_dataset_id", "pms_dataset_id", "ems_dataset_id")) {
            binding = linked();
            binding.put(field, UUID.randomUUID());
            assertEquals(503, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
        }
    }

    @Test void invalidIdentityAndUnavailableActorCannotReadMetadata() {
        assertEquals(400, assertThrows(TagtogException.class, () -> service.context(0, actor)).status);
        assertEquals(401, assertThrows(TagtogException.class, () -> service.context(18, null)).status);
        actor.setRoles(Set.of());
        assertEquals(401, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
        verifyNoInteractions(jdbc);
    }

    @Test void malformedPersistedIdsOrTimestampFailClosed() {
        for (String field : List.of("pms_project_id", "ems_event_id", "version")) {
            binding = linked();
            binding.put(field, 0L);
            assertEquals(503, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
        }
        binding = linked();
        binding.put("updated_at", "not a timestamp");
        assertEquals(503, assertThrows(TagtogException.class, () -> service.context(18, actor)).status);
    }

    @Test void entireContextOperationIsMarkedReadOnly() {
        var transaction = ProjectConnectorEventService.class.getAnnotation(Transactional.class);
        assertNotNull(transaction);
        assertTrue(transaction.readOnly());
    }
}
