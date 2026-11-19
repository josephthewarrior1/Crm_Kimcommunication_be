package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Explicit first classification of an existing TAGTOG event; all changes commit together. */
@Service
public class ProjectConnectorClassificationService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ProjectConnectorConfig config;
    private final ProjectConnectorService connector;
    private final ProjectConnectorProfileCopier copier;
    private final AuditLogService audit;
    public ProjectConnectorClassificationService(JdbcTemplate db,ObjectMapper json,ProjectConnectorConfig config,
            ProjectConnectorService connector,ProjectConnectorProfileCopier copier,AuditLogService audit) {
        this.db=db;this.json=json;this.config=config;this.connector=connector;this.copier=copier;this.audit=audit;
    }
    public record Resolution(String destination,Long expectedVersion,String reviewHash,String expiresAt) {}
    @Transactional(readOnly=true)
    public Map<String,Object> preview(long projectId,String destination,AppUser actor) {
        Plan plan=plan(projectId,destination,actor,false);
        String expiresAt=config.clock.instant().plusSeconds(300).toString();
        var result=view(plan);result.put("canApply",plan.conflicts.isEmpty());result.put("conflicts",plan.conflicts);
        result.put("reviewHash",proof(plan,actor,expiresAt));result.put("expiresAt",expiresAt);return result;
    }
    @Transactional
    public Map<String,Object> apply(long projectId,Resolution input,AppUser actor) {
        requireAdmin(actor);if(input==null||input.expectedVersion()==null||input.expectedVersion()<1
                ||input.reviewHash()==null||!input.reviewHash().matches("[0-9a-f]{64}"))throw invalid();
        Instant expires;
        try{expires=Instant.parse(input.expiresAt());}catch(RuntimeException ex){throw invalid();}
        Instant now=config.clock.instant();
        if(!expires.isAfter(now)||expires.isAfter(now.plusSeconds(301)))throw changed("The classification review expired; preview again");
        var scope=config.scope();db.execute("SELECT pg_advisory_xact_lock(18447,"+(int)(scope.companyId()^(scope.companyId()>>>32))+")");
        Plan plan=plan(projectId,input.destination(),actor,true);
        if(input.expectedVersion()!=number(plan.link,"version")||!MessageDigest.isEqual(
                proof(plan,actor,input.expiresAt()).getBytes(StandardCharsets.US_ASCII),input.reviewHash().getBytes(StandardCharsets.US_ASCII)))
            throw changed("The reviewed classification or contact data changed; preview again");
        if(!plan.conflicts.isEmpty())throw changed(plan.conflicts.get(0).get("message"));
        var targets=new LinkedHashMap<Long,Long>();var copied=new LinkedHashMap<Long,ProjectConnectorProfileCopier.Copied>();
        for(Person person:plan.people.values()) {
            long target=person.targetId==null?number(person.profile,"id"):person.targetId;
            if(person.copy){var value=copier.copy(number(person.profile,"id"),plan.destination);copied.put(number(person.profile,"id"),value);target=value.profileId();}
            targets.put(number(person.profile,"id"),target);
        }
        var flagCopies=new LinkedHashMap<Long,Long>();for(var value:copied.values())flagCopies.putAll(value.flagIds());
        if(!flagCopies.isEmpty())copier.restoreFlagLinks(flagCopies,plan.preservedFlagIds);
        for(Person person:plan.people.values())if(person.origin!=null&&person.targetMapping==null) {
            long source=number(person.profile,"id"),target=targets.get(source);Long emailId=nullable(person.origin.get("email_id"));
            if(person.copy&&emailId!=null){emailId=copied.get(source).emailIds().get(emailId);if(emailId==null)throw changed("A reviewed email relationship changed");}
            boolean managed=Boolean.TRUE.equals(person.origin.get("managed"));
            db.update("INSERT INTO public.tagtog_crm_person_links(company_id,ems_dataset_id,source_person_key,database_id,managed,profile_snapshot,email_id,email_snapshot,destination) VALUES (?,?,?,?,?,?::jsonb,?,?::jsonb,?)",
                    plan.scope.companyId(),plan.scope.emsDatasetId(),person.key,target,managed,managed?text(connector.profile(target)):null,
                    emailId,emailId==null?null:text(connector.emailRow(emailId)),plan.destination);
        }
        for(var participant:plan.participants) {
            long source=number(participant,"database_id"),target=targets.get(source);
            if(source!=target&&db.update("UPDATE public.event_participants SET database_id=? WHERE id=? AND event_id=? AND database_id=?",target,number(participant,"id"),plan.eventId,source)!=1)
                throw changed("A reviewed event participant changed");
        }
        for(var registration:plan.registrations)
            if(db.update("UPDATE public.tagtog_crm_registration_links SET destination=? WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND registration_id=? AND participant_id=?",
                    plan.destination,plan.scope.companyId(),plan.scope.pmsDatasetId(),projectId,number(registration,"registration_id"),number(registration,"participant_id"))!=1)
                throw changed("A reviewed registration mapping changed");
        if(plan.event.get("sync_destination")==null&&db.update("UPDATE public.events SET sync_destination=? WHERE id=? AND sync_destination IS NULL",plan.destination,plan.eventId)!=1)
            throw changed("The event classification changed");
        long version=number(plan.link,"version")+1;
        if(db.update("UPDATE public.tagtog_crm_project_links SET destination=?,version=?,client_company_id=?,event_snapshot=?::jsonb,source_hash=?,payload_hash=?,updated_at=now() WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND version=? AND destination IS NULL",
                plan.destination,version,"PARTICIPANT".equals(plan.destination)?null:plan.link.get("client_company_id"),
                Boolean.TRUE.equals(plan.link.get("managed"))?text(connector.event(plan.eventId)):valueText(plan.link.get("event_snapshot")),
                "0".repeat(64),"0".repeat(64),plan.scope.companyId(),plan.scope.pmsDatasetId(),projectId,number(plan.link,"version"))!=1)
            throw changed("The project classification changed");
        audit.recordUserAction(actor,"TAGTOG_CONNECTOR","CLASSIFY_PROJECT",plan.eventId,node(plan.event.get("row_json")).path("name").asText(),
                "Explicit classification "+plan.destination+" for PMS project "+projectId+"; version "+version+"; profile copies="+plan.copies+"; participant IDs retained");
        var result=view(plan);result.put("version",version);result.put("counts",result.remove("impact"));result.put("nextAction","PREVIEW_SYNC");return result;
    }
    /** Native Edit must not split a linked profile independently of connector provenance. */
    @Transactional(readOnly=true)
    public boolean linkedEvent(long eventId) {
        if(!config.enabled){if(config.tagtogEnabled())throw new TagtogException(503,"CONNECTOR_CLASSIFICATION_UNAVAILABLE","The TAGTOG classification check is unavailable; use Data terhubung after access is restored");return false;}var scope=config.scope();
        return !db.queryForList("SELECT event_id FROM public.tagtog_crm_project_links WHERE company_id=? AND event_id=?",scope.companyId(),eventId).isEmpty();
    }
    private Plan plan(long projectId,String destination,AppUser actor,boolean lock) {
        requireAdmin(actor);if(projectId<=0||ProjectConnectorService.exactDestination(destination)==null)throw invalid();
        var scope=config.scope();
        var link=one("SELECT l.*,to_jsonb(l)::text AS row_json FROM public.tagtog_crm_project_links l WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=?"+(lock?" FOR UPDATE":""),scope.companyId(),scope.pmsDatasetId(),projectId);
        if(link==null||!scope.datasetId().equals(link.get("crm_dataset_id"))||!scope.emsDatasetId().equals(link.get("ems_dataset_id")))throw changed("The reviewed project relationship is unavailable");
        if(link.get("destination")!=null)throw changed("A classified project keeps its saved destination");
        long eventId=number(link,"event_id");
        if(!actor.getRoles().contains(Role.ADMIN)&&(actor.getAllowedEventIds()==null||!actor.getAllowedEventIds().contains(eventId)))throw denied();
        var event=one("SELECT e.id,e.sync_destination,to_jsonb(e)::text AS row_json FROM public.events e WHERE id=?"+(lock?" FOR UPDATE":""),eventId);
        if(event==null)throw changed("The reviewed CRM event is unavailable");
        var p=new Plan(scope,projectId,eventId,destination,link,event);
        if(event.get("sync_destination")!=null&&!destination.equals(event.get("sync_destination")))p.conflict("EVENT_DESTINATION_CHANGED","An already classified event keeps its saved destination");
        if(Boolean.TRUE.equals(link.get("managed"))&&!Objects.equals(connector.event(eventId),node(link.get("event_snapshot"))))
            p.conflict("EVENT_EDITED","The managed event has a manual edit; review it before classifying");
        p.participants=db.queryForList("SELECT ep.id,ep.database_id,to_jsonb(ep)::text AS row_json FROM public.event_participants ep WHERE event_id=? ORDER BY ep.id"+(lock?" FOR UPDATE":""),eventId);
        p.registrations=db.queryForList("SELECT r.*,to_jsonb(r)::text AS row_json FROM public.tagtog_crm_registration_links r WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? ORDER BY registration_id"+(lock?" FOR UPDATE":""),scope.companyId(),scope.pmsDatasetId(),projectId);
        if(p.participants.size()>2000||p.registrations.size()>2000)throw changed("Review this event in smaller batches before classifying");
        if(p.participants.stream().map(row->number(row,"database_id")).distinct().count()!=p.participants.size())
            p.conflict("DUPLICATE_EVENT_CONTACT","Several event participants share one source contact; review their exact identities first");
        Set<String> sourceKeys=new LinkedHashSet<>();Set<Long> mappedParticipants=new LinkedHashSet<>();
        for(var registration:p.registrations) {
            String key=String.valueOf(registration.get("source_person_key"));
            if(!sourceKeys.add(key)||!mappedParticipants.add(number(registration,"participant_id")))p.conflict("AMBIGUOUS_SOURCE_MAPPING","Several registrations share a source or native participant identity");
            if(registration.get("destination")!=null&&!destination.equals(registration.get("destination")))p.conflict("REGISTRATION_DESTINATION_CHANGED","A registration has a conflicting saved destination");
            var participant=p.participants.stream().filter(row->number(row,"id")==number(registration,"participant_id")).findFirst().orElse(null);
            if(participant==null){p.conflict("PARTICIPANT_BINDING_CHANGED","A mapped participant no longer belongs to this event");continue;}
            if(Boolean.TRUE.equals(registration.get("managed"))&&!ProjectConnectorService.participantOwnedEqual(connector.participant(number(participant,"id")),node(registration.get("participant_snapshot"))))
                p.conflict("PARTICIPANT_EDITED","A managed attendance record has a manual edit");
        }
        var ids=p.participants.stream().map(row->number(row,"database_id")).distinct().sorted().toList();
        Set<String> plannedEmails=new LinkedHashSet<>();
        for(long id:ids) {
            var profile=one("SELECT d.id,d.database_destination,d.is_active,to_jsonb(d)::text AS row_json FROM public.databases d WHERE id=?"+(lock?" FOR UPDATE":""),id);
            if(profile==null){p.conflict("CONTACT_MISSING","A reviewed contact is no longer available");continue;}
            var person=new Person(profile);p.people.put(id,person);
            person.emails=db.queryForList("SELECT e.id,e.email,e.email_type,e.is_corporate,to_jsonb(e)::text AS row_json FROM public.database_emails e WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),id);
            person.flags=db.queryForList("SELECT f.id,to_jsonb(f)::text AS row_json FROM public.flagged_identities f WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),id);
            person.removals=db.queryForList("SELECT r.id,to_jsonb(r)::text AS row_json FROM public.removal_requests r WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),id);
            var registration=p.registrations.stream().filter(r->p.participants.stream().anyMatch(ep->number(ep,"id")==number(r,"participant_id")&&number(ep,"database_id")==id)).findFirst().orElse(null);
            if(registration!=null) {
                person.key=String.valueOf(registration.get("source_person_key"));
                person.mappings=db.queryForList("SELECT l.*,to_jsonb(l)::text AS row_json FROM public.tagtog_crm_person_links l WHERE company_id=? AND ems_dataset_id=? AND source_person_key=? ORDER BY destination"+(lock?" FOR UPDATE":""),scope.companyId(),scope.emsDatasetId(),person.key);
                var origins=person.mappings.stream().filter(row->number(row,"database_id")==id&&Objects.equals(profile.get("database_destination"),row.get("destination"))).toList();
                if(origins.size()!=1){p.conflict("PERSON_BINDING_CHANGED","A source person no longer has one exact native profile mapping");continue;}
                person.origin=origins.get(0);person.targetMapping=person.mappings.stream().filter(row->destination.equals(row.get("destination"))).findFirst().orElse(null);
                if(Boolean.TRUE.equals(person.origin.get("managed"))&&!Objects.equals(connector.profile(id),node(person.origin.get("profile_snapshot"))))p.conflict("CONTACT_EDITED","A managed contact has a manual edit");
                Long emailId=nullable(person.origin.get("email_id"));
                if(emailId!=null&&person.emails.stream().noneMatch(e->number(e,"id")==emailId))p.conflict("EMAIL_BINDING_CHANGED","A mapped email no longer belongs to the reviewed contact");
                if(Boolean.TRUE.equals(person.origin.get("managed"))&&emailId!=null&&!Objects.equals(connector.emailRow(emailId),node(person.origin.get("email_snapshot"))))p.conflict("EMAIL_EDITED","A managed contact email has a manual edit");
            }
            if(destination.equals(profile.get("database_destination"))){person.targetId=id;continue;}
            if(person.origin==null){p.conflict("MANUAL_CONTACT_REVIEW_REQUIRED","A manual event contact has no exact EMS source mapping; review it before creating another destination profile");continue;}
            if(person.targetMapping!=null) {
                person.targetId=number(person.targetMapping,"database_id");
                person.target=one("SELECT d.id,d.database_destination,d.is_active,to_jsonb(d)::text AS row_json FROM public.databases d WHERE id=?"+(lock?" FOR UPDATE":""),person.targetId);
                if(person.target==null||!destination.equals(person.target.get("database_destination")))p.conflict("TARGET_MAPPING_CHANGED","The saved destination profile no longer matches its classification");
                person.targetEmails=db.queryForList("SELECT e.id,e.email,e.email_type,e.is_corporate,to_jsonb(e)::text AS row_json FROM public.database_emails e WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),person.targetId);
                person.targetFlags=db.queryForList("SELECT f.id,to_jsonb(f)::text AS row_json FROM public.flagged_identities f WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),person.targetId);
                person.targetRemovals=db.queryForList("SELECT r.id,to_jsonb(r)::text AS row_json FROM public.removal_requests r WHERE database_id=? ORDER BY id"+(lock?" FOR UPDATE":""),person.targetId);
                if(Boolean.TRUE.equals(person.targetMapping.get("managed"))&&!Objects.equals(connector.profile(person.targetId),node(person.targetMapping.get("profile_snapshot"))))p.conflict("TARGET_CONTACT_EDITED","A managed destination contact has a manual edit");
                Long targetEmail=nullable(person.targetMapping.get("email_id"));
                if(targetEmail!=null&&person.targetEmails.stream().noneMatch(e->number(e,"id")==targetEmail))p.conflict("TARGET_EMAIL_BINDING_CHANGED","A destination email no longer belongs to its saved contact");
                if(Boolean.TRUE.equals(person.targetMapping.get("managed"))&&targetEmail!=null&&!Objects.equals(connector.emailRow(targetEmail),node(person.targetMapping.get("email_snapshot"))))p.conflict("TARGET_EMAIL_EDITED","A managed destination email has a manual edit");
                if(!person.flags.isEmpty()||!person.removals.isEmpty()||Boolean.FALSE.equals(profile.get("is_active"))&&person.target!=null&&!Boolean.FALSE.equals(person.target.get("is_active")))p.conflict("RESTRICTIONS_REVIEW_REQUIRED","Review restrictions before reusing an existing destination profile");
            } else {
                person.copy=true;p.copies++;p.emailCopies+=person.emails.size();p.flagCopies+=person.flags.size();p.removalCopies+=person.removals.size();
                if("PARTICIPANT".equals(destination)) {
                    JsonNode source=node(profile.get("row_json"));Long companyId=jsonIdentity(source,"company_id"),branchId=jsonIdentity(source,"branch_id");
                    if(companyId!=null){person.company=one("SELECT c.id,c.group_id,to_jsonb(c)::text AS row_json FROM public.companies c WHERE id=?"+(lock?" FOR UPDATE":""),companyId);
                        if(person.company==null)p.conflict("ORGANIZATION_CHANGED","The reviewed company is no longer available");
                        else {Long groupId=nullable(person.company.get("group_id"));if(groupId!=null)person.group=one("SELECT g.id,to_jsonb(g)::text AS row_json FROM public.groups g WHERE id=?"+(lock?" FOR UPDATE":""),groupId);}}
                    if(branchId!=null)person.branch=one("SELECT b.id,to_jsonb(b)::text AS row_json FROM public.company_branches b WHERE id=?"+(lock?" FOR UPDATE":""),branchId);
                }
                for(var email:person.emails)if("PARTICIPANT".equals(destination)||"personal".equals(String.valueOf(email.get("email_type")).toLowerCase(java.util.Locale.ROOT))) {
                    if(!plannedEmails.add(String.valueOf(email.get("email")).trim().toLowerCase(java.util.Locale.ROOT)))p.conflict("DUPLICATE_DESTINATION_EMAIL","Several reviewed contacts would create the same personal email in the selected destination");
                    var matches=db.queryForList("SELECT id FROM public.database_emails WHERE database_destination=? AND lower(email)=lower(?) AND LOWER(COALESCE(email_type,''))='personal'",destination,email.get("email"));
                    if(!matches.isEmpty())p.conflict("EMAIL_REVIEW_REQUIRED","An email already exists in the selected destination; review its exact source mapping first");
                }
            }
        }
        Set<Long> destinationIds=new LinkedHashSet<>();
        for(var participant:p.participants){Person person=p.people.get(number(participant,"database_id"));if(person==null)continue;
            if(person.copy||person.targetId!=null&&person.targetId!=number(participant,"database_id"))p.reassigned++;
            if(!person.copy&&person.targetId!=null&&!destinationIds.add(person.targetId))p.conflict("DUPLICATE_EVENT_CONTACT","The selected destination would collapse two event participants");}
        Set<Long> copiedFlagIds=new LinkedHashSet<>();
        for(Person person:p.people.values())for(var flag:person.flags) {
            if(person.copy)copiedFlagIds.add(number(flag,"id"));
            else if(person.targetId!=null&&person.targetId==number(person.profile,"id"))p.preservedFlagIds.add(number(flag,"id"));
        }
        for(Person person:p.people.values())if(person.copy)for(var flag:person.flags) {
            JsonNode linked=node(flag.get("row_json")).path("linked_flag_id");
            if(!linked.isMissingNode()&&!linked.isNull()&&(!linked.canConvertToLong()||!copiedFlagIds.contains(linked.longValue())&&!p.preservedFlagIds.contains(linked.longValue())))
                p.conflict("LINKED_RESTRICTIONS_REVIEW_REQUIRED","A linked restriction points outside the reviewed profiles; review its exact destination first");
        }
        return p;
    }
    private Map<String,Object> view(Plan p){var result=new LinkedHashMap<String,Object>();result.put("companyId",p.scope.companyId());result.put("datasetId",p.scope.datasetId());result.put("sourceProjectId",p.projectId);result.put("eventId",p.eventId);result.put("destination",p.destination);result.put("version",number(p.link,"version"));result.put("impact",Map.of("profilesCreated",p.copies,"profilesReused",p.people.size()-p.copies,"participantsReassigned",p.reassigned,"emailsCopied",p.emailCopies,"flagsCopied",p.flagCopies,"removalsCopied",p.removalCopies,"clientCompanyLinkCleared","PARTICIPANT".equals(p.destination)&&p.link.get("client_company_id")!=null));return result;}
    private String proof(Plan p,AppUser actor,String expiresAt){
        var state=new ArrayList<Object>();Collections.addAll(state,p.scope,actor.getId(),p.projectId,p.eventId,p.destination,expiresAt,p.link.get("row_json"),p.event.get("row_json"),p.participants,p.registrations,p.conflicts,p.copies,p.reassigned,p.emailCopies,p.flagCopies,p.removalCopies);
        for(Person person:p.people.values())Collections.addAll(state,person.profile,person.emails,person.flags,person.removals,person.mappings,person.target,person.targetEmails,person.targetFlags,person.targetRemovals,person.company,person.branch,person.group);
        try{Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(config.secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return HexFormat.of().formatHex(mac.doFinal(json.writeValueAsBytes(state)));}catch(Exception ex){throw new IllegalStateException("Classification proof unavailable");}
    }
    private Map<String,Object> one(String sql,Object...args){var rows=db.queryForList(sql,args);if(rows.size()>1)throw changed("The reviewed relationship is ambiguous");return rows.isEmpty()?null:rows.get(0);}
    private JsonNode node(Object value){if(value==null)return null;try{return json.readTree(value.toString());}catch(Exception ex){throw new IllegalStateException("Invalid saved connector snapshot");}}
    private static long number(Map<String,Object> row,String key){Object value=row.get(key);if(!(value instanceof Number n)||n.longValue()<=0)throw changed("The reviewed record identity is invalid");return n.longValue();}
    private static Long nullable(Object value){return value==null?null:((Number)value).longValue();}
    private static Long jsonIdentity(JsonNode row,String key){JsonNode value=row.path(key);return value.isIntegralNumber()&&value.canConvertToLong()&&value.longValue()>0?value.longValue():null;}
    private static String text(JsonNode node){return node==null?null:node.toString();}
    private static String valueText(Object value){return value==null?null:value.toString();}
    private static void requireAdmin(AppUser actor){if(actor==null||actor.getId()==null||actor.getId()<=0||actor.getRoles()==null||!actor.getRoles().contains(Role.ADMIN))throw denied();}
    private static TagtogException denied(){return new TagtogException(403,"CONNECTOR_CLASSIFICATION_ADMIN_REQUIRED","An administrator must review the first classification");}
    private static TagtogException invalid(){return new TagtogException(400,"CONNECTOR_CLASSIFICATION_INVALID","Choose COMPANY or PARTICIPANT and use the current classification review");}
    private static TagtogException changed(String message){return new TagtogException(409,"CONNECTOR_CLASSIFICATION_CHANGED",message);}
    private static final class Plan {
        final ProjectConnectorConfig.Scope scope;final long projectId,eventId;final String destination;final Map<String,Object> link,event;
        List<Map<String,Object>> participants=List.of(),registrations=List.of();final LinkedHashMap<Long,Person> people=new LinkedHashMap<>();
        final List<Map<String,String>> conflicts=new ArrayList<>();final Set<Long> preservedFlagIds=new LinkedHashSet<>();int copies,emailCopies,flagCopies,removalCopies,reassigned;
        Plan(ProjectConnectorConfig.Scope scope,long projectId,long eventId,String destination,Map<String,Object>link,Map<String,Object>event){this.scope=scope;this.projectId=projectId;this.eventId=eventId;this.destination=destination;this.link=link;this.event=event;}
        void conflict(String code,String message){if(conflicts.stream().noneMatch(row->code.equals(row.get("code"))))conflicts.add(Map.of("code",code,"message",message));}
    }
    private static final class Person {
        final Map<String,Object> profile;String key;Map<String,Object> origin,targetMapping,target,company,branch,group;Long targetId;boolean copy;
        List<Map<String,Object>> emails=List.of(),flags=List.of(),removals=List.of(),mappings=List.of(),targetEmails=List.of(),targetFlags=List.of(),targetRemovals=List.of();
        Person(Map<String,Object> profile){this.profile=profile;}
    }
}
