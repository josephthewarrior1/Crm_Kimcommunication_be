package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectConnectorClassificationServiceTest {
    @Test void sameDestinationAddsClassificationOnlyAndReplaysCannotWriteAgain() {
        Fixture f=new Fixture();String old=f.json(f.profiles.get(41L)),attendance=f.json(f.participants.get(0));
        var preview=f.preview("COMPANY");assertEquals(true,preview.get("canApply"));assertEquals(0,((Map<?,?>)preview.get("impact")).get("profilesCreated"));
        assertTrue(f.writes.isEmpty());var result=f.apply(preview);assertEquals(2L,result.get("version"));assertEquals("COMPANY",f.link.get("destination"));
        assertEquals(old,f.json(f.profiles.get(41L)));assertEquals(attendance,f.json(f.participants.get(0)));verifyNoInteractions(f.copier);
        assertEquals("COMPANY",f.registrations.get(0).get("destination"));int writes=f.writes.size();
        assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);assertEquals(writes,f.writes.size());
    }
    @Test void differentDestinationCopiesExactProfileAndRetainsParticipantIdentityNotesApprovalsAndOtherEvents() {
        Fixture f=new Fixture();f.flags.put(41L,List.of(map("id",81L,"linked_flag_id",null,"status","confirmed","evidence_notes","Retain restriction")));
        f.removals.put(41L,List.of(map("id",91L,"status","done","notes","Retain takeout")));
        f.profiles.get(41L).put("is_active",false);
        Map<String,Object> other=map("id",62L,"event_id",12L,"database_id",41L,"notes","Other event");f.participants.add(other);
        String original=f.json(f.profiles.get(41L)),oldOther=f.json(other),oldMapping=f.json(f.mappings.get(0));
        var preview=f.preview("PARTICIPANT");assertEquals(true,preview.get("canApply"));var impact=(Map<?,?>)preview.get("impact");
        assertEquals(1,impact.get("profilesCreated"));assertEquals(1,impact.get("participantsReassigned"));assertEquals(1,impact.get("flagsCopied"));assertEquals(1,impact.get("removalsCopied"));
        assertTrue(f.writes.isEmpty());f.apply(preview);
        assertEquals(original,f.json(f.profiles.get(41L)));assertEquals(oldOther,f.json(other));assertEquals(oldMapping,f.json(f.mappings.get(0)));
        var participant=f.participants.get(0);assertEquals(61L,participant.get("id"));assertEquals(1041L,participant.get("database_id"));
        assertEquals("Retain notes",participant.get("notes"));assertEquals("approve",participant.get("confirmation_status"));assertEquals("attended",participant.get("attendance_status"));
        assertEquals(61L,f.registrations.get(0).get("participant_id"));assertEquals("PARTICIPANT",f.registrations.get(0).get("destination"));
        assertEquals(2,f.mappings.size());assertEquals("participant:1",f.mappings.get(1).get("source_person_key"));assertEquals(false,f.mappings.get(1).get("managed"));
        verify(f.copier).copy(41L,"PARTICIPANT");verify(f.copier).restoreFlagLinks(Map.of(81L,1081L),Set.of());
        assertTrue(f.writes.stream().noneMatch(s->s.startsWith("UPDATE public.databases")||s.startsWith("UPDATE public.database_emails")));
    }
    @Test void existingExactPersonDestinationMappingIsReusedWithoutIdentityMatchingOrProfileCopies() {
        Fixture f=new Fixture();f.existingTarget();var preview=f.preview("PARTICIPANT");assertEquals(true,preview.get("canApply"));
        assertEquals(0,((Map<?,?>)preview.get("impact")).get("profilesCreated"));f.apply(preview);
        assertEquals(42L,f.participants.get(0).get("database_id"));assertEquals(2,f.mappings.size());verifyNoInteractions(f.copier);
    }
    @Test void actorChoiceVersionProfileAndExpiryAreBoundToTheReviewBeforeAnyWrite() {
        for(String change:List.of("actor","choice","version","profile","event","expired","dataset")) {
            Fixture f=new Fixture();var preview=f.preview("PARTICIPANT");var input=f.resolution(preview);
            switch(change) {
                case "actor" -> f.actor.setId(8L);
                case "choice" -> input=new ProjectConnectorClassificationService.Resolution("COMPANY",input.expectedVersion(),input.reviewHash(),input.expiresAt());
                case "version" -> f.link.put("version",2L);
                case "profile" -> f.profiles.get(41L).put("manual_marker","Manual edit");
                case "event" -> f.event.put("notes","Changed after preview");
                case "expired" -> f.config.clock=Clock.fixed(Instant.parse("2026-11-12T10:06:00Z"),ZoneOffset.UTC);
                case "dataset" -> f.link.put("crm_dataset_id",UUID.randomUUID());
                default -> throw new AssertionError();
            }
            var request=input;assertEquals(409,assertThrows(TagtogException.class,()->f.service.apply(101,request,f.actor)).status,change);
            assertTrue(f.writes.isEmpty(),change);verifyNoInteractions(f.copier,f.audit);
        }
    }
    @Test void reusedTargetEmailsAndRestrictionsCannotChangeAfterPreview() {
        for(String change:List.of("email","flag","removal")) {
            Fixture f=new Fixture();f.existingTarget();var preview=f.preview("PARTICIPANT");
            if(change.equals("email"))f.emails.get(42L).get(0).put("email","changed@example.test");
            if(change.equals("flag"))f.flags.put(42L,List.of(map("id",82L,"status","confirmed")));
            if(change.equals("removal"))f.removals.put(42L,List.of(map("id",92L,"status","done")));
            assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
        }
    }
    @Test void copiedOrganizationUsesReviewedCompanyBranchAndGroupValues() {
        for(String table:List.of("company","branch","group")) {
            Fixture f=new Fixture();f.profiles.get(41L).put("company_id",20L);f.profiles.get(41L).put("branch_id",21L);
            f.company.put("name","Original company");f.branch.put("address","Original branch");f.group.put("name","Original group");
            var preview=f.preview("PARTICIPANT");assertEquals(true,preview.get("canApply"));
            (table.equals("company")?f.company:table.equals("branch")?f.branch:f.group).put("manual_marker","Changed after review");
            assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
        }
    }
    @Test void manualManagedContactAndAttendanceEditsStayBlocked() {
        for(String kind:List.of("profile","attendance","target")) {
            Fixture f=new Fixture();
            if(kind.equals("profile")){f.mappings.get(0).put("managed",true);f.mappings.get(0).put("profile_snapshot","{\"manual_marker\":\"old\"}");}
            if(kind.equals("attendance"))f.registrations.get(0).put("participant_snapshot","{\"participant_status\":\"registered\",\"attendance_status\":\"registered\"}");
            if(kind.equals("target")){f.existingTarget();f.mappings.get(1).put("managed",true);f.mappings.get(1).put("profile_snapshot","{\"old\":true}");}
            var preview=f.preview("PARTICIPANT");assertEquals(false,preview.get("canApply"));assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);assertTrue(f.writes.isEmpty());
        }
    }
    @Test void sharedPersonalEmailCopiesAndDuplicateSourceContactsAreRejectedInPreview() {
        for(boolean sharedEmail:List.of(true,false)) {
            Fixture f=new Fixture();f.addPerson(43,63,73,"participant:2",sharedEmail?"synthetic@example.test":"second@example.test");
            if(!sharedEmail)f.participants.get(1).put("database_id",41L);
            var preview=f.preview("PARTICIPANT");assertEquals(false,preview.get("canApply"));
            String expected=sharedEmail?"DUPLICATE_DESTINATION_EMAIL":"DUPLICATE_EVENT_CONTACT";
            assertTrue(((List<?>)preview.get("conflicts")).stream().anyMatch(c->expected.equals(((Map<?,?>)c).get("code"))));
            assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
        }
    }
    @Test void existingEmailOwnerIsAConflictNotAnImplicitPersonMerge() {
        Fixture f=new Fixture();f.profiles.put(42L,map("id",42L,"database_destination","PARTICIPANT","is_active",true));
        f.emails.put(42L,List.of(map("id",52L,"email","SYNTHETIC@example.test","email_type","personal","is_corporate",true)));
        var preview=f.preview("PARTICIPANT");assertEquals(false,preview.get("canApply"));assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
        assertTrue(((List<?>)preview.get("conflicts")).stream().anyMatch(c->"EMAIL_REVIEW_REQUIRED".equals(((Map<?,?>)c).get("code"))));
    }
    @Test void aBlockedEmailReviewCannotBecomeAnApplyTokenWhenTheExternalOwnerDisappears() {
        Fixture f=new Fixture();f.profiles.put(42L,map("id",42L,"database_destination","PARTICIPANT","is_active",true));f.emails.put(42L,new ArrayList<>(List.of(map("id",52L,"email","synthetic@example.test","email_type","personal","is_corporate",false))));
        var blocked=f.preview("PARTICIPANT");assertEquals(false,blocked.get("canApply"));f.emails.get(42L).clear();
        assertEquals(409,assertThrows(TagtogException.class,()->f.apply(blocked)).status);assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
    }
    @Test void manualUnmappedProfilesAndOutOfReviewLinkedRestrictionsDoNotCreateGuessedCopies() {
        for(boolean unmapped:List.of(true,false)) {
            Fixture f=new Fixture();if(unmapped)f.registrations.clear();else f.flags.put(41L,List.of(map("id",81L,"linked_flag_id",999L,"status","confirmed")));
            var preview=f.preview("PARTICIPANT");assertEquals(false,preview.get("canApply"));assertEquals(409,assertThrows(TagtogException.class,()->f.apply(preview)).status);
            assertTrue(f.writes.isEmpty());verifyNoInteractions(f.copier);
        }
    }
    @Test void savedClassificationCannotBeChangedAndManagersCannotResolveIt() {
        Fixture f=new Fixture();f.link.put("destination","COMPANY");assertEquals(409,assertThrows(TagtogException.class,()->f.preview("PARTICIPANT")).status);
        Fixture manager=new Fixture();manager.actor.setRoles(Set.of(Role.MANAGER));assertEquals(403,assertThrows(TagtogException.class,()->manager.preview("COMPANY")).status);
        verifyNoInteractions(manager.db,manager.copier,manager.audit);
    }
    @Test void nativeGuardFailsClosedIfTagtogIsOnButConnectorIsDisabled() {
        Fixture f=new Fixture();f.config.enabled=false;when(f.config.tagtogEnabled()).thenReturn(true);
        assertEquals(503,assertThrows(TagtogException.class,()->f.service.linkedEvent(11)).status);verifyNoInteractions(f.db);
        when(f.config.tagtogEnabled()).thenReturn(false);assertFalse(f.service.linkedEvent(11));verifyNoInteractions(f.db);
    }

    private static final class Fixture {
        final ObjectMapper json=new ObjectMapper();final ProjectConnectorConfig config=mock(ProjectConnectorConfig.class);
        final UUID crm=UUID.fromString("00000000-0000-4000-8000-000000000001"),pms=UUID.fromString("00000000-0000-4000-8000-000000000002"),ems=UUID.fromString("00000000-0000-4000-8000-000000000003");
        final AppUser actor=AppUser.builder().id(7L).roles(Set.of(Role.ADMIN)).build();
        final List<String> writes=new ArrayList<>();final Map<String,Object> link=map("company_id",3L,"pms_dataset_id",pms,"pms_project_id",101L,"crm_dataset_id",crm,"ems_dataset_id",ems,"ems_event_id",21L,"event_id",11L,"version",1L,"managed",false,"destination",null,"client_company_id",null,"event_snapshot",null);
        final Map<String,Object> event=map("id",11L,"name","Synthetic event","sync_destination",null,"notes","Retain event notes");
        final Map<String,Object> company=map("id",20L,"group_id",22L),branch=map("id",21L),group=map("id",22L);
        final List<Map<String,Object>> participants=new ArrayList<>(),registrations=new ArrayList<>(),mappings=new ArrayList<>();
        final Map<Long,Map<String,Object>> profiles=new LinkedHashMap<>();final Map<Long,List<Map<String,Object>>> emails=new LinkedHashMap<>(),flags=new LinkedHashMap<>(),removals=new LinkedHashMap<>();
        final JdbcTemplate db=mock(JdbcTemplate.class,this::database);
        final ProjectConnectorService connector=mock(ProjectConnectorService.class);
        final ProjectConnectorProfileCopier copier=mock(ProjectConnectorProfileCopier.class);
        final AuditLogService audit=mock(AuditLogService.class);
        final ProjectConnectorClassificationService service=new ProjectConnectorClassificationService(db,json,config,connector,copier,audit);
        Fixture(){config.secret="synthetic-classification-secret-".repeat(3);config.clock=Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"),ZoneOffset.UTC);config.enabled=true;
            when(config.scope()).thenReturn(new ProjectConnectorConfig.Scope(3,crm,pms,ems));addPerson(41,61,71,"participant:1","synthetic@example.test");
            when(connector.profile(anyLong())).thenAnswer(c->json.valueToTree(profiles.get(c.getArgument(0))));
            when(connector.event(anyLong())).thenAnswer(c->json.valueToTree(event));
            when(connector.participant(anyLong())).thenAnswer(c->json.readTree("{\"participant_status\":\"confirm\",\"attendance_status\":\"attended\",\"confirmation_status\":\"approve\",\"pre_event_approval_status\":\"approve\"}"));
            when(copier.copy(anyLong(),anyString())).thenAnswer(c->{long id=c.getArgument(0),target=id+1000;var copy=new LinkedHashMap<>(profiles.get(id));copy.put("id",target);copy.put("database_destination",c.getArgument(1));profiles.put(target,copy);var em=new LinkedHashMap<Long,Long>();for(var row:emails.getOrDefault(id,List.of()))em.put(number(row,"id"),number(row,"id")+1000);var fl=new LinkedHashMap<Long,Long>();for(var row:flags.getOrDefault(id,List.of()))fl.put(number(row,"id"),number(row,"id")+1000);return new ProjectConnectorProfileCopier.Copied(target,em,fl);});
        }
        void addPerson(long profile,long participant,long registration,String key,String address){profiles.put(profile,map("id",profile,"database_destination","COMPANY","is_active",true,"first_name","Synthetic contact "+profile));
            emails.put(profile,new ArrayList<>(List.of(map("id",profile+10,"email",address,"email_type","company","is_corporate",true))));
            participants.add(map("id",participant,"event_id",11L,"database_id",profile,"participant_status","confirm","attendance_status","attended","confirmation_status","approve","notes","Retain notes"));
            registrations.add(map("registration_id",registration,"participant_id",participant,"source_person_key",key,"destination",null,"managed",true,"participant_snapshot","{\"participant_status\":\"confirm\",\"attendance_status\":\"attended\"}"));
            mappings.add(map("source_person_key",key,"database_id",profile,"destination","COMPANY","managed",false,"email_id",profile+10,"profile_snapshot",null,"email_snapshot",null));
        }
        void existingTarget(){profiles.put(42L,map("id",42L,"database_destination","PARTICIPANT","is_active",true,"first_name","Existing exact target"));emails.put(42L,new ArrayList<>(List.of(map("id",52L,"email","synthetic@example.test","email_type","personal","is_corporate",false))));mappings.add(map("source_person_key","participant:1","database_id",42L,"destination","PARTICIPANT","managed",false,"email_id",52L,"profile_snapshot",null,"email_snapshot",null));}
        Map<String,Object> preview(String destination){return service.preview(101,destination,actor);}
        ProjectConnectorClassificationService.Resolution resolution(Map<String,Object> preview){return new ProjectConnectorClassificationService.Resolution((String)preview.get("destination"),((Number)preview.get("version")).longValue(),(String)preview.get("reviewHash"),(String)preview.get("expiresAt"));}
        Map<String,Object> apply(Map<String,Object> preview){return service.apply(101,resolution(preview),actor);}
        String json(Object value){try{return json.writeValueAsString(value);}catch(Exception e){throw new AssertionError(e);}}
        Map<String,Object> row(Map<String,Object> value){var out=new LinkedHashMap<>(value);out.put("row_json",json(value));return out;}
        Object database(InvocationOnMock call)throws Throwable {
            Object[] raw=call.getRawArguments();if(raw.length==0||!(raw[0] instanceof String sql))return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
            Object[] args=raw.length==2&&raw[1] instanceof Object[] a?a:Arrays.copyOfRange(raw,1,raw.length);
            if(call.getMethod().getName().equals("queryForList")) {
                if(sql.contains("FROM public.tagtog_crm_project_links"))return List.of(row(link));
                if(sql.contains("FROM public.events e"))return List.of(row(event));
                if(sql.contains("FROM public.companies c"))return List.of(row(company));
                if(sql.contains("FROM public.company_branches b"))return List.of(row(branch));
                if(sql.contains("FROM public.groups g"))return List.of(row(group));
                if(sql.contains("FROM public.event_participants ep"))return participants.stream().filter(p->Objects.equals(p.get("event_id"),args[0])).map(this::row).toList();
                if(sql.contains("FROM public.tagtog_crm_registration_links"))return registrations.stream().map(this::row).toList();
                if(sql.contains("FROM public.databases d")){var p=profiles.get(((Number)args[0]).longValue());return p==null?List.of():List.of(row(p));}
                if(sql.contains("FROM public.database_emails e"))return emails.getOrDefault(((Number)args[0]).longValue(),List.of()).stream().map(this::row).toList();
                if(sql.contains("FROM public.flagged_identities"))return flags.getOrDefault(((Number)args[0]).longValue(),List.of()).stream().map(this::row).toList();
                if(sql.contains("FROM public.removal_requests"))return removals.getOrDefault(((Number)args[0]).longValue(),List.of()).stream().map(this::row).toList();
                if(sql.contains("FROM public.tagtog_crm_person_links"))return mappings.stream().filter(m->Objects.equals(m.get("source_person_key"),args[2])).map(this::row).toList();
                if(sql.startsWith("SELECT id FROM public.database_emails")){var out=new ArrayList<Map<String,Object>>();for(var entry:emails.entrySet())if(Objects.equals(profiles.get(entry.getKey()).get("database_destination"),args[0]))for(var e:entry.getValue())if("personal".equals(String.valueOf(e.get("email_type")).toLowerCase(Locale.ROOT))&&String.valueOf(e.get("email")).equalsIgnoreCase(String.valueOf(args[1])))out.add(Map.of("id",e.get("id")));return out;}
                throw new AssertionError(sql);
            }
            if(call.getMethod().getName().equals("update")){writes.add(sql);
                if(sql.startsWith("UPDATE public.event_participants"))participants.stream().filter(p->Objects.equals(p.get("id"),args[1])).findFirst().orElseThrow().put("database_id",args[0]);
                if(sql.startsWith("UPDATE public.tagtog_crm_registration_links"))registrations.stream().filter(r->Objects.equals(r.get("registration_id"),args[4])).findFirst().orElseThrow().put("destination",args[0]);
                if(sql.startsWith("UPDATE public.events"))event.put("sync_destination",args[0]);
                if(sql.startsWith("UPDATE public.tagtog_crm_project_links")){link.put("destination",args[0]);link.put("version",args[1]);}
                if(sql.startsWith("INSERT INTO public.tagtog_crm_person_links"))mappings.add(map("source_person_key",args[2],"database_id",args[3],"managed",args[4],"destination",args[8]));
                return 1;
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
        }
    }
    private static LinkedHashMap<String,Object> map(Object...values){var result=new LinkedHashMap<String,Object>();for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);return result;}
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
}
