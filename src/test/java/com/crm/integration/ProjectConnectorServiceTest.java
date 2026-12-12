package com.crm.integration;

import com.crm.domain.*;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static com.crm.integration.ProjectConnectorRequest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProjectConnectorServiceTest {
    private final ObjectMapper json=new ObjectMapper();private JdbcTemplate jdbc;private ProjectConnectorConfig config;private AuditLogService audit;private ProjectConnectorService service;private AppUser actor;
    private final ProjectConnectorConfig.Scope scope=new ProjectConnectorConfig.Scope(3,UUID.fromString("00000000-0000-4000-8000-000000000001"),UUID.fromString("00000000-0000-4000-8000-000000000002"),UUID.fromString("00000000-0000-4000-8000-000000000003"));
    private Map<String,Object> binding;private List<Map<String,Object>> emails=List.of();private Map<String,Object> personBinding,registrationBinding;private String profile,emailSnapshot,participantSnapshot;private String eventDestination="PARTICIPANT";
    @BeforeEach void setup(){jdbc=mock(JdbcTemplate.class);config=mock(ProjectConnectorConfig.class);when(config.updateMapping(anyString())).thenCallRealMethod();audit=mock(AuditLogService.class);when(config.scope()).thenReturn(scope);service=new ProjectConnectorService(jdbc,json,config,audit);actor=AppUser.builder().id(7L).roles(Set.of(Role.MANAGER)).allowedEventIds(Set.of(99L)).build();
        when(jdbc.queryForList(anyString(),any(Object[].class))).thenAnswer(invocation->{String sql=invocation.getArgument(0);if(sql.startsWith("SELECT * FROM public.tagtog_crm_project_links"))return binding==null?List.of():List.of(binding);if(sql.startsWith("SELECT * FROM public.tagtog_crm_person_links"))return personBinding==null?List.of():List.of(personBinding);if(sql.startsWith("SELECT * FROM public.tagtog_crm_registration_links"))return registrationBinding==null?List.of():List.of(registrationBinding);if(sql.contains("FROM public.database_emails e JOIN"))return emails;if(sql.contains("AS snapshot FROM public.events"))return List.of(Map.of("snapshot","{\"name\":\"Old CRM event\",\"date_start\":\"2026-01-01\",\"date_end\":\"2026-01-02\",\"sync_destination\":"+(eventDestination==null?"null":"\""+eventDestination+"\"")+"}"));if(sql.contains("AS snapshot FROM public.databases"))return profile==null?List.of():List.of(Map.of("snapshot",profile));if(sql.contains("AS snapshot FROM public.database_emails"))return emailSnapshot==null?List.of():List.of(Map.of("snapshot",emailSnapshot));if(sql.contains("AS snapshot FROM public.event_participants"))return participantSnapshot==null?List.of():List.of(Map.of("snapshot",participantSnapshot));if(sql.startsWith("SELECT event_id,database_id FROM public.event_participants"))return List.of(Map.of("event_id",99L,"database_id",42L));return List.of();});
    }
    private ProjectConnectorRequest request(List<Registration> regs,List<ContactLink> links,Long target,long version){return new ProjectConnectorRequest(10L,"a".repeat(64),version,77L,target,null,new Project("PMS project","2026-11-04","2026-11-05"),regs,links,"PARTICIPANT");}
    private Registration reg(long id,Long participant,String email){return new Registration(id,participant,"Alex Example",email,null,null,null,null,"PENDING",null);}
    @SuppressWarnings("unchecked") private Map<String,Object> preview(ProjectConnectorRequest request){return (Map<String,Object>)service.preview(request,actor);}
    @SuppressWarnings("unchecked") private List<Map<String,Object>> conflicts(Map<String,Object> p){return (List<Map<String,Object>>)p.get("conflicts");}
    @Test void previewAndApplyRequireCurrentAssignmentToTheDestination() {
        var request = request(List.of(), List.of(), 99L, 0);
        assertEquals(true, preview(request).get("canApply"));

        actor.setAllowedEventIds(Set.of(100L));
        assertEquals(403, assertThrows(TagtogException.class, () -> service.preview(request, actor)).status);
        assertEquals(403, assertThrows(TagtogException.class, () -> service.apply(request, actor)).status);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
    @Test void previewWithNoEmsEventIsReadOnlyAndEstimatesCreation(){var r=new ProjectConnectorRequest(10L,"a".repeat(64),0L,null,null,null,new Project("PMS project","2026-11-04","2026-11-05"),List.of(),List.of(),"PARTICIPANT");var result=preview(r);assertEquals(true,result.get("canApply"));assertEquals(0L,result.get("version"));verify(jdbc,never()).execute(anyString());verify(jdbc,never()).update(anyString(),any(Object[].class));assertThrows(TagtogException.class,()->service.apply(r,actor));}
    @Test void emailMatchNeverCreatesOrAutoMergesEvenForSharedCorporateEmails(){emails=List.of(Map.of("id",42L,"name","Existing","email","same@example.test","active",true));var result=preview(request(List.of(reg(1,1L,"same@example.test")),List.of(),null,0));assertEquals(false,result.get("canApply"));assertTrue(conflicts(result).stream().anyMatch(c->"CONTACT_MATCH_REQUIRES_LINK".equals(c.get("code"))));assertEquals(409,assertThrows(TagtogException.class,()->service.apply(request(List.of(reg(1,1L,"same@example.test")),List.of(),null,0),actor)).status);verify(jdbc,never()).update(anyString(),any(Object[].class));verify(jdbc,never()).queryForObject(anyString(),eq(Long.class),any(Object[].class));}
    @Test void explicitExistingContactStaysReadOnly(){emails=List.of(Map.of("id",42L,"name","Existing","email","same@example.test","active",true));profile="{\"database_destination\":\"PARTICIPANT\",\"first_name\":\"Old CRM name\",\"last_name\":\"Preserved\",\"is_active\":true}";var result=preview(request(List.of(reg(1,1L,"same@example.test")),List.of(new ContactLink("participant:1",42L)),99L,0));assertEquals(true,result.get("canApply"));assertTrue(conflicts(result).isEmpty());verify(jdbc,never()).update(anyString(),any(Object[].class));}
    @Test void repeatedSourceEmailRequiresExplicitContactResolution(){var result=preview(request(List.of(reg(1,1L,"same@example.test"),reg(2,2L,"SAME@example.test")),List.of(),null,0));assertEquals(false,result.get("canApply"));assertTrue(conflicts(result).stream().anyMatch(c->"DUPLICATE_SOURCE_EMAIL".equals(c.get("code"))));}
    @Test void twoRegistrationsCannotCollapseIntoOneNativeEventContact(){profile="{\"database_destination\":\"PARTICIPANT\",\"is_active\":true}";var result=preview(request(List.of(reg(1,1L,"one@example.test"),reg(2,2L,"two@example.test")),List.of(new ContactLink("participant:1",42L),new ContactLink("participant:2",42L)),99L,0));assertTrue(conflicts(result).stream().anyMatch(c->"DUPLICATE_EVENT_CONTACT".equals(c.get("code"))));}
    @Test void inactiveContactCannotBeReactivated(){profile="{\"database_destination\":\"PARTICIPANT\",\"is_active\":false}";var result=preview(request(List.of(reg(1,1L,"x@example.test")),List.of(new ContactLink("participant:1",42L)),null,0));assertTrue(conflicts(result).stream().anyMatch(c->"CONTACT_INACTIVE".equals(c.get("code"))));}
    @Test void oldEventBindingAndStaleVersionCannotBeOverwritten(){binding=map("version",2L,"event_id",99L,"managed",false,"crm_dataset_id",scope.datasetId(),"ems_dataset_id",scope.emsDatasetId(),"ems_event_id",77L,"client_company_id",null);var result=preview(request(List.of(),List.of(),100L,1));assertTrue(conflicts(result).stream().anyMatch(c->"VERSION_CONFLICT".equals(c.get("code"))));assertTrue(conflicts(result).stream().anyMatch(c->"EVENT_BINDING_IMMUTABLE".equals(c.get("code"))));assertThrows(TagtogException.class,()->service.apply(request(List.of(),List.of(),100L,1),actor));verify(jdbc).execute(contains("pg_advisory_xact_lock"));verify(jdbc,never()).update(anyString(),any(Object[].class));}
    @Test void managedTargetManualEditIsConflictBeforeAnyBusinessWrite(){binding=map("version",1L,"event_id",99L,"managed",true,"crm_dataset_id",scope.datasetId(),"ems_dataset_id",scope.emsDatasetId(),"ems_event_id",77L,"client_company_id",null,"event_snapshot","{\"name\":\"Last synced name\"}");var result=preview(request(List.of(),List.of(),null,1));assertTrue(conflicts(result).stream().anyMatch(c->"EVENT_EDITED".equals(c.get("code"))));assertThrows(TagtogException.class,()->service.apply(request(List.of(),List.of(),null,1),actor));verify(jdbc,never()).update(anyString(),any(Object[].class));}
    @Test void unchangedSourceIsNoOpEvenWhenLinkedOldEventHasDifferentFields()throws Exception{var req=request(List.of(),List.of(),null,1);var canonical=new LinkedHashMap<String,Object>();canonical.put("sourceHash",req.sourceHash());canonical.put("destination","PARTICIPANT");canonical.put("project",req.project());canonical.put("emsEventId",req.emsEventId());canonical.put("registrations",List.of());String hash=ProjectConnectorConfig.sha(json.valueToTree(canonical).toString());binding=map("version",1L,"event_id",99L,"managed",false,"crm_dataset_id",scope.datasetId(),"ems_dataset_id",scope.emsDatasetId(),"ems_event_id",77L,"client_company_id",null,"payload_hash",hash,"source_hash",req.sourceHash());var result=(Map<?,?>)service.apply(req,actor);assertEquals(1L,result.get("version"));assertEquals(true,((Map<?,?>)result.get("counts")).get("noOp"));verify(jdbc,never()).update(anyString(),any(Object[].class));
        verify(audit).recordSync(actor,99L,AuditLogService.SyncSource.EMS,0,0,0,0,0);
        verifyNoMoreInteractions(audit);
    }
    @Test void stableNativeParticipantOrEventRegistrationKeysAreComputedByServer(){assertEquals("participant:17",ProjectConnectorService.personKey(77L,reg(1,17L,null)));assertEquals("event:77:registration:1",ProjectConnectorService.personKey(77L,reg(1,null,null)));assertThrows(TagtogException.class,()->ProjectConnectorService.validate(request(List.of(reg(1,1L,null),reg(2,1L,null)),List.of(),null,0),actor,false));}
    @Test void preservesAttendanceTruthAndDoesNotTreatHistoricalAbsentTimestampAsPresent(){var a=new Registration(1L,1L,"Alex",null,null,null,null,null,"ACCEPTED",new Attendance("ABSENT","2026-11-04T07:00:00Z",null));assertEquals("registered",ProjectConnectorService.statusFields(a).path("attendance_status").asText());var present=new Registration(1L,1L,"Alex",null,null,null,null,null,"ACCEPTED",new Attendance("CHECKED_OUT","2026-11-04T07:00:00Z","2026-11-04T08:00:00Z"));assertEquals("attended",ProjectConnectorService.statusFields(present).path("attendance_status").asText());assertEquals("confirm",ProjectConnectorService.statusFields(present).path("participant_status").asText());var declined=new Registration(1L,1L,"Alex",null,null,null,null,null,"DECLINED",null);assertEquals("pending",ProjectConnectorService.statusFields(declined).path("pre_event_approval_status").asText());}
    @Test void rejectsMissingVersionReversedDatesAndInvalidCheckOut(){var good=request(List.of(),List.of(),null,0);assertThrows(TagtogException.class,()->ProjectConnectorService.validate(new ProjectConnectorRequest(10L,good.sourceHash(),null,77L,null,null,good.project(),List.of(),List.of()),actor,true));var bad=new Registration(1L,1L,"Alex",null,null,null,null,null,"ACCEPTED",new Attendance("CHECKED_OUT","2026-11-04T08:00:00Z","2026-11-04T07:00:00Z"));assertThrows(TagtogException.class,()->ProjectConnectorService.validate(request(List.of(bad),List.of(),null,0),actor,false));}
    @Test void unknownAttendancePreservesImportedHistoryWhileKnownAbsenceCanCorrectIt()throws Exception{var current=json.readTree("{\"participant_status\":\"confirm\",\"attendance_status\":\"attended\",\"confirmation_status\":\"approve\",\"pre_event_approval_status\":\"approve\"}");var unknown=new Registration(1L,1L,"Alex",null,null,null,null,null,"ACCEPTED",null);var kept=ProjectConnectorService.statusFields(unknown,current);assertEquals("attended",kept.path("attendance_status").asText());assertEquals("confirm",kept.path("participant_status").asText());var declined=new Registration(1L,1L,"Alex",null,null,null,null,null,"DECLINED",null);var history=ProjectConnectorService.statusFields(declined,current);assertEquals("attended",history.path("attendance_status").asText());assertEquals("unable_to_attend",history.path("participant_status").asText());assertEquals("approve",history.path("confirmation_status").asText());var absent=new Registration(1L,1L,"Alex",null,null,null,null,null,"ACCEPTED",new Attendance("ABSENT","2026-11-04T07:00:00Z",null));assertEquals("registered",ProjectConnectorService.statusFields(absent,current).path("attendance_status").asText());}
    @Test void applyLocksEveryNativeRowBeforeDriftSnapshotsAndBusinessWritesWhilePreviewDoesNotLock(){
        String eventSnapshot="{\"name\":\"Old CRM event\",\"date_start\":\"2026-01-01\",\"date_end\":\"2026-01-02\",\"sync_destination\":\"PARTICIPANT\"}";
        profile="{\"database_destination\":\"PARTICIPANT\",\"first_name\":\"Old CRM name\",\"last_name\":\"\",\"is_active\":true}";emailSnapshot="{\"email\":\"old@example.test\",\"email_type\":\"personal\",\"database_id\":42}";participantSnapshot="{\"participant_status\":\"registered\",\"attendance_status\":\"registered\",\"confirmation_status\":\"pending\",\"pre_event_approval_status\":\"pending\"}";
        binding=map("version",1L,"event_id",99L,"managed",true,"crm_dataset_id",scope.datasetId(),"ems_dataset_id",scope.emsDatasetId(),"ems_event_id",77L,"client_company_id",null,"event_snapshot",eventSnapshot,"payload_hash","old");
        personBinding=map("database_id",42L,"managed",true,"profile_snapshot",profile,"email_id",51L,"email_snapshot",emailSnapshot);registrationBinding=map("source_person_key","participant:1","participant_id",61L,"managed",true,"participant_snapshot",participantSnapshot);
        var reg=new Registration(1L,1L,"Alex Example","new@example.test",null,null,null,null,"ACCEPTED",new Attendance("PRESENT","2026-11-04T07:00:00Z",null));var req=request(List.of(reg),List.of(),null,1);
        assertEquals(true,preview(req).get("canApply"));verify(jdbc,never()).queryForList(contains("FOR UPDATE"),any(Object[].class));clearInvocations(jdbc);
        service.apply(req,actor);var order=inOrder(jdbc);order.verify(jdbc).execute(contains("pg_advisory_xact_lock"));
        order.verify(jdbc).queryForList(eq("SELECT id FROM public.events WHERE id=? FOR UPDATE"),eq(99L));order.verify(jdbc).queryForList(contains("AS snapshot FROM public.events"),eq(99L));
        order.verify(jdbc).queryForList(eq("SELECT id FROM public.databases WHERE id=? FOR UPDATE"),eq(42L));order.verify(jdbc).queryForList(contains("AS snapshot FROM public.databases"),eq(42L));
        order.verify(jdbc).queryForList(eq("SELECT id FROM public.database_emails WHERE id=? FOR UPDATE"),eq(51L));order.verify(jdbc).queryForList(contains("AS snapshot FROM public.database_emails"),eq(51L));
        order.verify(jdbc).queryForList(eq("SELECT id FROM public.event_participants WHERE id=? FOR UPDATE"),eq(61L));order.verify(jdbc).queryForList(contains("AS snapshot FROM public.event_participants"),eq(61L));
        order.verify(jdbc).update(startsWith("UPDATE public.events SET"),any(Object[].class));order.verify(jdbc).update(startsWith("UPDATE public.databases SET"),any(Object[].class));order.verify(jdbc).update(startsWith("UPDATE public.database_emails SET"),any(Object[].class));order.verify(jdbc).update(startsWith("UPDATE public.event_participants SET"),any(Object[].class));
    }
    @Test void newEventsRequireExplicitClassificationAndExistingEventsKeepTheirOwnClassification(){
        var old=request(List.of(),List.of(),null,0);
        var missing=new ProjectConnectorRequest(old.sourceProjectId(),old.sourceHash(),old.expectedVersion(),old.emsEventId(),null,null,old.project(),old.registrations(),old.contactLinks());
        assertTrue(conflicts(preview(missing)).stream().anyMatch(c->"DESTINATION_REQUIRED".equals(c.get("code"))));
        eventDestination="COMPANY";
        assertTrue(conflicts(preview(request(List.of(),List.of(),99L,0))).stream().anyMatch(c->"DESTINATION_MISMATCH".equals(c.get("code"))));
        eventDestination=null;
        assertTrue(conflicts(preview(request(List.of(),List.of(),99L,0))).stream().anyMatch(c->"DESTINATION_REQUIRED".equals(c.get("code"))));
        verify(jdbc,never()).update(anyString(),any(Object[].class));
    }
    @Test void nativeContactAndEmailSelectionStayInsideTheEventClassification(){
        profile="{\"database_destination\":\"COMPANY\",\"is_active\":true}";
        var result=preview(request(List.of(reg(1,1L,"one@example.test")),List.of(new ContactLink("participant:1",42L)),99L,0));
        assertTrue(conflicts(result).stream().anyMatch(c->"CONTACT_DESTINATION_MISMATCH".equals(c.get("code"))));
        verify(jdbc).queryForList(contains("source_person_key=? AND destination=?"),eq(3L),eq(scope.emsDatasetId()),eq("participant:1"),eq("PARTICIPANT"));
        verify(jdbc).queryForList(contains("d.database_destination=? AND e.database_destination=?"),eq("one@example.test"),eq("PARTICIPANT"),eq("PARTICIPANT"));
    }
    @Test void optionalOrganizationPreservesAbsentFieldsAndDoesNotAttachParticipantsToCompanyMasters()throws Exception{
        var previous=json.readTree("{\"database_destination\":\"PARTICIPANT\",\"company_id\":null,\"branch_id\":null,\"institution_name\":\"Existing institution\",\"organization_brand_name\":\"Existing brand\",\"organization_website\":\"https://existing.test\"}");
        var absent=ProjectConnectorService.profileFields(reg(1,1L,null),"PARTICIPANT",previous,null,actor);
        assertEquals("Existing institution",absent.path("institution_name").asText());assertEquals("Existing brand",absent.path("organization_brand_name").asText());
        var source=new Registration(1L,1L,"Alex",null,null,"Role","Legacy employer","Legacy industry","PENDING",null,"New institution","professional",new Organization(null,"New brand",null,null,null,null,null,null,null,null));
        var updated=ProjectConnectorService.profileFields(source,"PARTICIPANT",previous,123L,actor);
        assertTrue(updated.path("company_id").isNull());assertTrue(updated.path("branch_id").isNull());assertEquals("New institution",updated.path("institution_name").asText());assertEquals("New brand",updated.path("organization_brand_name").asText());assertEquals("https://existing.test",updated.path("organization_website").asText());
        var company=ProjectConnectorService.profileFields(source,"COMPANY",null,123L,actor);assertEquals(123L,company.path("company_id").asLong());assertTrue(company.path("organization_brand_name").isNull());
    }
    @Test void crmApprovalChangesArePreservedWhileSourceOwnedDriftStillConflicts()throws Exception{
        var saved=json.readTree("{\"participant_status\":\"registered\",\"attendance_status\":\"registered\",\"confirmation_status\":\"pending\",\"pre_event_approval_status\":\"pending\"}");
        var current=((com.fasterxml.jackson.databind.node.ObjectNode)saved).deepCopy();current.put("confirmation_status","decline");current.put("pre_event_approval_status","approve");
        assertTrue(ProjectConnectorService.participantOwnedEqual(current,saved));
        var desired=ProjectConnectorService.statusFields(reg(1,1L,null),current);assertEquals("decline",desired.path("confirmation_status").asText());assertEquals("approve",desired.path("pre_event_approval_status").asText());
        current.put("attendance_status","attended");assertFalse(ProjectConnectorService.participantOwnedEqual(current,saved));
    }
    @Test void timestampOnlyReplayKeepsAllExistingGraphIdsDatesSnapshotsAndVersion()throws Exception{
        var registration=new Registration(17L,17L,"Alex Example",null,null,null,null,null,"ACCEPTED",null,null,null,null,"2026-11-16T11:04:04.123456+07:00");
        var req=request(List.of(registration),List.of(),null,4);var canonical=new LinkedHashMap<String,Object>();canonical.put("sourceHash",req.sourceHash());canonical.put("destination","PARTICIPANT");canonical.put("project",req.project());canonical.put("emsEventId",req.emsEventId());canonical.put("registrations",List.of(SourceRegistrationTime.legacyRegistration(json,registration)));
        String hash=ProjectConnectorConfig.sha(json.valueToTree(canonical).toString());
        binding=map("version",4L,"event_id",99L,"managed",false,"crm_dataset_id",scope.datasetId(),"ems_dataset_id",scope.emsDatasetId(),"ems_event_id",77L,"client_company_id",null,"payload_hash",hash,"source_hash",req.sourceHash());
        personBinding=map("database_id",42L,"managed",false,"source_person_key","participant:17","destination","PARTICIPANT");profile="{\"database_destination\":\"PARTICIPANT\",\"is_active\":true}";
        registrationBinding=map("participant_id",1355L,"managed",false,"source_person_key","participant:17","destination","PARTICIPANT");participantSnapshot="{\"participant_status\":\"registered\",\"attendance_status\":\"registered\",\"confirmation_status\":\"pending\",\"pre_event_approval_status\":\"pending\"}";
        String sql="UPDATE public.tagtog_crm_registration_links SET source_registered_at=?::timestamptz WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND registration_id=? AND participant_id=? AND source_registered_at IS DISTINCT FROM ?::timestamptz";
        when(jdbc.update(eq(sql),any(Object[].class))).thenReturn(1,0);
        var preview=preview(req);assertEquals(false,((Map<?,?>)preview.get("counts")).get("noOp"));assertEquals(1,((Map<?,?>)preview.get("counts")).get("sourceRegisteredAtUpdates"));verify(jdbc,never()).update(anyString(),any(Object[].class));
        var first=(Map<?,?>)service.apply(req,actor);assertEquals(4L,first.get("version"));assertEquals(99L,first.get("eventId"));assertEquals(1,((Map<?,?>)first.get("counts")).get("sourceRegisteredAtUpdates"));assertEquals(0,((Map<?,?>)first.get("counts")).get("created"));
        var repeat=(Map<?,?>)service.apply(req,actor);assertEquals(4L,repeat.get("version"));assertEquals(true,((Map<?,?>)repeat.get("counts")).get("noOp"));
        verify(jdbc,times(2)).update(eq(sql),eq("2026-11-16T04:04:04.123456Z"),eq(3L),eq(scope.pmsDatasetId()),eq(10L),eq(17L),eq(1355L),eq("2026-11-16T04:04:04.123456Z"));
        var writes=org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream().filter(i->i.getMethod().getName().equals("update")).toList();assertEquals(2,writes.size());assertTrue(writes.stream().allMatch(i->sql.equals(i.getArgument(0))));verify(jdbc,never()).queryForObject(anyString(),eq(Long.class),any(Object[].class));
        verify(audit,times(2)).recordSync(actor,99L,AuditLogService.SyncSource.EMS,0,0,1,0,0);
        verifyNoMoreInteractions(audit);
    }
    private static Map<String,Object> map(Object...pairs){var result=new LinkedHashMap<String,Object>();for(int i=0;i<pairs.length;i+=2)result.put((String)pairs[i],pairs[i+1]);return result;}
}
