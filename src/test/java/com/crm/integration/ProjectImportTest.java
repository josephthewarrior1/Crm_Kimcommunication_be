package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectImportTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final ProjectImportService service = new ProjectImportService(db,json,audit);
    private final ProjectConnectorConfig.ImportScope scope = new ProjectConnectorConfig.ImportScope(9,UUID.randomUUID(),UUID.randomUUID());
    private final AppUser admin = AppUser.builder().id(1L).roles(Set.of(Role.ADMIN)).build();
    private final Map<Long, ProjectImportService.Event> events = new HashMap<>();

    private ProjectImportRequest request(long id, String name, String proof) {
        return new ProjectImportRequest(scope.pmsDatasetId(), id, name, "Package A", null, null, "COMPANY", proof);
    }

    @SuppressWarnings("unchecked")
    private void store() {
        when(db.query(anyString(), any(RowMapper.class), anyLong())).thenAnswer(call -> {
            var row = events.get((Long)call.getArgument(2));
            return row == null ? List.of() : List.of(row);
        });
        when(db.queryForObject(contains("INSERT INTO public.events"), eq(Long.class), any(Object[].class))).thenAnswer(call -> {
            Object[] argv = (Object[])call.getRawArguments()[2];
            long id = ((Long)argv[4]) + 1000;
            events.put((Long)argv[4],new ProjectImportService.Event(id,(UUID)argv[5],(String)argv[6],(String)argv[0],
                    (LocalDate)argv[1],(LocalDate)argv[2],(String)argv[3],(String)argv[7],(String)argv[8]));
            return id;
        });
    }

    @Test void selectedIdsStayDistinctAndRepeatedConfirmationsAreIdempotent() {
        store();
        for (long id : List.of(4L,5L)) {
            var preview = service.review(scope, request(id,"Same name",null), admin, false);
            assertEquals("CREATE", preview.action());
            assertNull(preview.eventId());
            assertFalse(events.containsKey(id));
            var confirmed = request(id,"Same name",preview.expectedState());
            assertEquals(id+1000,service.review(scope,confirmed,admin,true).eventId());
            assertEquals("EXISTING",service.review(scope,confirmed,admin,true).action());
        }
        assertEquals(2, events.size());
        verify(audit).recordSync(admin,1004L,AuditLogService.SyncSource.PMS,1,0,0,0,0);
        verify(audit).recordSync(admin,1004L,AuditLogService.SyncSource.PMS,0,0,1,0,0);
        var update = service.review(scope, request(4,"Renamed",null),admin,false);
        assertEquals("UPDATE",update.action());
        assertEquals(409,assertThrows(TagtogException.class,
                () -> service.review(scope,request(4,"Renamed","a".repeat(64)),admin,true)).status);
        assertEquals("UPDATE",service.review(scope,request(4,"Renamed",update.expectedState()),admin,true).action());
        verify(audit).recordSyncFailure(admin,1004L, AuditLogService.SyncSource.PMS);
        verify(audit).recordSync(admin,1004L,AuditLogService.SyncSource.PMS,0,1,0,0,0);
        verify(db).update(startsWith("UPDATE public.events"), eq("Renamed"), isNull(), isNull(), anyString(), eq("Package: Package A"), eq("Package A"), eq(1004L));
        verify(db,times(2)).queryForObject(contains("INSERT INTO public.events"),eq(Long.class),any(Object[].class));
    }

    @Test void creatingManagerGetsOnlyTheNewEvent() {
        store();
        var manager = AppUser.builder().id(7L).roles(Set.of(Role.MANAGER)).allowedEventIds(Set.of()).build();
        var preview = service.review(scope,request(4,"New",null),manager,false);
        var result = service.review(scope,request(4,"New",preview.expectedState()),manager,true);
        verify(db).update("INSERT INTO public.user_allowed_events(user_id,event_id) VALUES (?,?)",7L,result.eventId());
        assertEquals("CREATE", result.action());
    }

    @Test void blocksForeignDatasetsLegacyAmbiguityOtherEventRolesAndNativeEdits() {
        store();
        var req = request(6,"One",null);
        var other = new ProjectConnectorConfig.ImportScope(20,UUID.randomUUID(),UUID.randomUUID());
        assertEquals(403,assertThrows(TagtogException.class, () -> service.review(other,req,admin,false)).status);
        events.put(6L,new ProjectImportService.Event(16,null,null,"One",null,null,"COMPANY",null,null));
        assertEquals(409,assertThrows(TagtogException.class, () -> service.review(scope,req,admin,false)).status);
        var manager = AppUser.builder().id(2L).roles(Set.of(Role.MANAGER)).allowedEventIds(Set.of(99L)).build();
        assertEquals(403,assertThrows(TagtogException.class, () -> service.review(scope,req,manager,false)).status);
        events.put(6L,new ProjectImportService.Event(16,scope.pmsDatasetId(),"b".repeat(64),"Edited locally",null,null,"COMPANY",null,null));
        assertEquals(409,assertThrows(TagtogException.class, () -> service.review(scope,req,admin,false)).status);
        verifyNoInteractions(audit);
    }

    @Test void changingAddOnRetainsEventAndLocalNotesAndNeedsAFreshConfirmation() {
        store();
        var first = service.review(scope,request(9,"Title",null),admin,false);
        service.review(scope,request(9,"Title",first.expectedState()),admin,true);
        var event = events.get(9L);
        events.put(9L,new ProjectImportService.Event(event.id(),event.source(),event.hash(),event.name(),
                event.start(),event.end(),event.destination(),"CRM note | Package: Package A",null));
        var next = new ProjectImportRequest(scope.pmsDatasetId(),9,"Title","Package B",
                null,null,"COMPANY",null);
        var preview = service.review(scope,next,admin,false);
        assertEquals("UPDATE", preview.action());
        assertEquals(event.id(), preview.eventId());
        var stale = new ProjectImportRequest(scope.pmsDatasetId(),9,"Title","Package B",
                null,null,"COMPANY",first.expectedState());
        assertEquals(409,assertThrows(TagtogException.class,() -> service.review(scope,stale,admin,true)).status);
        var confirmed = new ProjectImportRequest(scope.pmsDatasetId(),9,"Title","Package B",
                null,null,"COMPANY",preview.expectedState());
        service.review(scope,confirmed,admin,true);
        verify(db).update(startsWith("UPDATE public.events"),eq("Title"),isNull(),isNull(),anyString(),
                eq("CRM note | Package: Package A | Package: Package B"),eq("Package B"),eq(event.id()));
    }

    @Test void reconfirmingPreviouslyUsedLabelUpdatesCurrentAddOnAndPreservesAllNotes() {
        store();
        var create = service.review(scope, request(9,"Title",null), admin, false);
        service.review(scope,request(9,"Title",create.expectedState()),admin,true);
        var event = events.get(9L);
        String a = "Tele | Ops; ID: 2 / EV (A)";
        String b = "Tele VIP";
        String history = "Keep my note | Package: " + a + " | Package: " + b + " | Manual: don't change";
        var request = new ProjectImportRequest(scope.pmsDatasetId(),9,"Title",a,null,null,"COMPANY",null);
        for (String prior : new String[]{null,b}) { // both an old import and a newer confirmed import
            events.put(9L,new ProjectImportService.Event(event.id(),event.source(),event.hash(),event.name(),
                    null,null,"COMPANY",history,prior));
            var preview = service.review(scope,request,admin,false);
            assertEquals("UPDATE", preview.action());
            service.review(scope,new ProjectImportRequest(scope.pmsDatasetId(),9,"Title",a,
                    null,null,"COMPANY",preview.expectedState()),admin,true);
        }
        String expectedNotes = history + " | Package: " + a;
        verify(db,times(2)).update(startsWith("UPDATE public.events"),eq("Title"),isNull(),isNull(),eq(event.hash()),
                eq(expectedNotes),eq(a),eq(event.id()));
        events.put(9L,new ProjectImportService.Event(event.id(),event.source(),event.hash(),event.name(),
                null,null,"COMPANY",expectedNotes+" | Still writing",a));
        assertEquals("EXISTING",service.review(scope,request,admin,false).action());
        var repeated = new ProjectImportRequest(scope.pmsDatasetId(),9,"Title",a,null,null,"COMPANY",create.expectedState());
        assertEquals("EXISTING",service.review(scope,repeated,admin,true).action());
        verify(db,times(2)).update(startsWith("UPDATE public.events"),any(Object[].class));
    }

    @Test void changedPackageAppendsOneMarkerAndPreservesNativeNotes() {
        assertEquals("Native note | Package: One | Package: Two",
                ProjectImportService.packageNotes("Native note | Package: One", "Two"));
        String notes = "Native note | Package: One | Two";
        assertEquals(notes, ProjectImportService.packageNotes(notes, "One | Two"));
        assertEquals("Package: OneX | Package: One", ProjectImportService.packageNotes("Package: OneX", "One"));
    }

    @Test void datesAreStrictButOptionalAndApplyNeedsThePreview() {
        var row = json.createObjectNode().put("sourceDatasetId",scope.pmsDatasetId().toString()).put("sourceProjectId",1)
                .put("name","Project").put("addOn","Package A").put("destination","PARTICIPANT").putNull("dateStart").putNull("dateEnd");
        assertNull(ProjectImportRequest.parse(row,false).dateStart());
        assertThrows(TagtogException.class, () -> ProjectImportRequest.parse(row,true));
        row.put("addOn"," - ");
        assertThrows(TagtogException.class, () -> ProjectImportRequest.parse(row,false));
        row.put("addOn","Package A");
        row.put("dateStart","2025-02-29");
        assertThrows(TagtogException.class, () -> ProjectImportRequest.parse(row,false));
        row.put("dateStart","2024-02-29").put("dateEnd","2024-02-28");
        assertThrows(TagtogException.class, () -> ProjectImportRequest.parse(row,false));
        row.putNull("dateEnd");
        assertEquals(LocalDate.of(2024,2,29), ProjectImportRequest.parse(row,false).dateStart());
    }
}
