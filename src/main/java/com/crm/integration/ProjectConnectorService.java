package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;
import static com.crm.integration.ProjectConnectorRequest.*;

/** Native rows and their durable external keys commit together in one CRM database transaction. */
@Service
public class ProjectConnectorService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ProjectConnectorConfig config;
    private final AuditLogService audit;
    public ProjectConnectorService(JdbcTemplate jdbc,ObjectMapper json,ProjectConnectorConfig config,AuditLogService audit){this.jdbc=jdbc;this.json=json;this.config=config;this.audit=audit;}
    @Transactional(readOnly=true)
    public Object link(long projectId){if(projectId<=0)throw invalid("Project identity must be positive");var scope=config.scope();var row=project(scope,projectId);return row==null?null:view(scope,row);}
    @Transactional(readOnly=true)
    public Object preview(ProjectConnectorRequest request,AppUser actor){var p=plan(request,actor,false);return previewView(p);}
    @Transactional
    public Object apply(ProjectConnectorRequest request,AppUser actor){
        var scope=config.scope();
        // One company-wide transaction lock also serializes contact/email creation across different projects.
        jdbc.execute("SELECT pg_advisory_xact_lock(18447,"+(int)(scope.companyId()^(scope.companyId()>>>32))+")");
        var p=plan(request,actor,true);
        if(!p.conflicts.isEmpty()){
            if (p.eventCurrent != null) audit.recordSyncFailure(actor,p.eventId,AuditLogService.SyncSource.EMS);
            throw conflict(p.conflicts.get(0).get("code")+": "+p.conflicts.get(0).get("message"));
        }
        if(p.existing!=null && p.payloadHash.equals(p.existing.get("payload_hash"))) {
            int sourceTimeUpdates=0;
            for(var registration:p.registrations)sourceTimeUpdates+=saveSourceRegistrationTime(p,registration,registration.participantId);
            audit.recordSync(actor,p.eventId,AuditLogService.SyncSource.EMS,0,0,request.registrations().size(),0,0);
            var result=view(p.scope,p.existing);result.put("counts",countsWithSourceTimes(0,0,0,request.registrations().size(),sourceTimeUpdates==0,sourceTimeUpdates));return result;
        }
        int created=0,updated=0,linked=0,skipped=0;
        long eventId;
        if(p.eventId==null){
            eventId=insert("INSERT INTO public.events(name,event_type,date_start,date_end,target_participants,ems_event_id,ems_source,sync_destination,created_at,updated_at) VALUES (?,'other',?::date,?::date,0,?,'V2',?,LOCALTIMESTAMP,LOCALTIMESTAMP) RETURNING id",request.project().name().trim(),request.project().dateStart(),request.project().dateEnd(),request.emsEventId(),p.destination);
            created++;
        }else{eventId=p.eventId;if(p.existing==null)linked++;else if(p.eventManaged && !p.eventDesired.equals(p.eventCurrent)){
            jdbc.update("UPDATE public.events SET name=?,date_start=?::date,date_end=?::date,updated_at=LOCALTIMESTAMP WHERE id=?",request.project().name().trim(),request.project().dateStart(),request.project().dateEnd(),eventId);updated++;
        }}
        long version=p.existing==null?1:num(p.existing,"version")+1;
        if(p.existing==null)jdbc.update("INSERT INTO public.tagtog_crm_project_links(company_id,pms_dataset_id,pms_project_id,crm_dataset_id,ems_dataset_id,ems_event_id,event_id,client_company_id,managed,version,source_hash,payload_hash,event_snapshot,source_snapshot,destination) VALUES (?,?,?,?,?,?,?,?,?,?,?, ?,?::jsonb,?::jsonb,?)",p.scope.companyId(),p.scope.pmsDatasetId(),request.sourceProjectId(),p.scope.datasetId(),p.scope.emsDatasetId(),request.emsEventId(),eventId,request.crmClientCompanyId(),p.eventManaged,version,request.sourceHash(),p.payloadHash,p.eventManaged?text(p.eventDesired):null,text(json.valueToTree(request.project())),p.destination);
        for(var person:p.people.values()){
            if(person.mapping==null){
                if(person.contactId==null){
                    person.contactId=insertProfile(person.profileDesired,actor);
                    created++;
                    if(!email(person.reg.email()).isEmpty()){person.emailId=insertEmail(person.contactId,email(person.reg.email()),p.destination);created++;}
                    person.managed=true;
                }else linked++;
                JsonNode profile=person.managed?profile(person.contactId):null,emailSnapshot=person.emailId==null?null:emailRow(person.emailId);
                jdbc.update("INSERT INTO public.tagtog_crm_person_links(company_id,ems_dataset_id,source_person_key,database_id,managed,profile_snapshot,email_id,email_snapshot,destination) VALUES (?,?,?,?,?,?::jsonb,?,?::jsonb,?)",p.scope.companyId(),p.scope.emsDatasetId(),person.key,person.contactId,person.managed,text(profile),person.emailId,text(emailSnapshot),p.destination);
            }else if(person.managed){
                if(!person.profileDesired.equals(person.profileCurrent)){
                    updateProfile(person.contactId,person.profileDesired);updated++;
                }
                if(person.emailId==null && !email(person.reg.email()).isEmpty()){person.emailId=insertEmail(person.contactId,email(person.reg.email()),p.destination);created++;}
                else if(person.emailId!=null && !email(person.reg.email()).isEmpty() && !email(person.reg.email()).equals(person.emailCurrent.path("email").asText())){
                    jdbc.update("UPDATE public.database_emails SET email=?,domain=? WHERE id=?",email(person.reg.email()),domain(email(person.reg.email())),person.emailId);updated++;
                }
                jdbc.update(config.updateMapping("UPDATE public.tagtog_crm_person_links SET profile_snapshot=?::jsonb,email_id=?,email_snapshot=?::jsonb WHERE company_id=? AND ems_dataset_id=? AND source_person_key=? AND destination=?"),text(profile(person.contactId)),person.emailId,text(person.emailId==null?null:emailRow(person.emailId)),p.scope.companyId(),p.scope.emsDatasetId(),person.key,p.destination);
            }else skipped++;
        }
        // Connector totals also count the event, contact and email rows. Isolate participants for CRM history.
        int createdBefore=created, updatedBefore=updated, skippedBefore=skipped, linkedBefore=linked;
        int sourceTimeUpdates=0;
        for(var reg:p.registrations){
            long contactId=reg.person.contactId;
            Long participantId=reg.participantId;
            if(reg.mapping==null){
                if(participantId==null){
                    participantId=insert("INSERT INTO public.event_participants(event_id,database_id,participant_status,attendance_status,confirmation_status,pre_event_approval_status,created_at,updated_at) VALUES (?,?,?,?,?,?,LOCALTIMESTAMP,LOCALTIMESTAMP) RETURNING id",eventId,contactId,reg.desired.path("participant_status").asText(),reg.desired.path("attendance_status").asText(),reg.desired.path("confirmation_status").asText(),reg.desired.path("pre_event_approval_status").asText());created++;
                }else linked++;
                jdbc.update("INSERT INTO public.tagtog_crm_registration_links(company_id,pms_dataset_id,pms_project_id,registration_id,source_person_key,participant_id,managed,participant_snapshot,source_snapshot,destination) VALUES (?,?,?,?,?,?,?,?::jsonb,?::jsonb,?)",p.scope.companyId(),p.scope.pmsDatasetId(),request.sourceProjectId(),reg.reg.registrationId(),reg.person.key,participantId,reg.managed,reg.managed?text(participant(participantId)):null,text(SourceRegistrationTime.legacyRegistration(json,reg.reg)),p.destination);
            }else{
                if(reg.managed && !reg.desired.equals(reg.current)){
                    jdbc.update("UPDATE public.event_participants SET participant_status=?,attendance_status=?,confirmation_status=?,pre_event_approval_status=?,updated_at=LOCALTIMESTAMP WHERE id=?",reg.desired.path("participant_status").asText(),reg.desired.path("attendance_status").asText(),reg.desired.path("confirmation_status").asText(),reg.desired.path("pre_event_approval_status").asText(),participantId);updated++;
                }else skipped++;
                jdbc.update(config.updateMapping("UPDATE public.tagtog_crm_registration_links SET participant_snapshot=?::jsonb,source_snapshot=?::jsonb,destination=? WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND registration_id=?"),reg.managed?text(participant(participantId)):null,text(SourceRegistrationTime.legacyRegistration(json,reg.reg)),p.destination,p.scope.companyId(),p.scope.pmsDatasetId(),request.sourceProjectId(),reg.reg.registrationId());
            }
            sourceTimeUpdates+=saveSourceRegistrationTime(p,reg,participantId);
        }
        jdbc.update(config.updateMapping("UPDATE public.tagtog_crm_project_links SET version=?,source_hash=?,payload_hash=?,event_snapshot=?::jsonb,source_snapshot=?::jsonb,destination=?,updated_at=now() WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=?"),version,request.sourceHash(),p.payloadHash,p.eventManaged?text(event(eventId)):null,text(json.valueToTree(request.project())),p.destination,p.scope.companyId(),p.scope.pmsDatasetId(),request.sourceProjectId());
        audit.recordUserAction(actor,"TAGTOG_CONNECTOR","SYNC_PROJECT",eventId,request.project().name(),"Linked PMS project "+request.sourceProjectId()+" to EMS event "+request.emsEventId()+"; version "+version+"; created="+created+", updated="+updated+", linked="+linked);
        audit.recordSync(actor,eventId,AuditLogService.SyncSource.EMS,created-createdBefore,updated-updatedBefore,
                skipped-skippedBefore,linked-linkedBefore,0);
        var result=view(p.scope,project(p.scope,request.sourceProjectId()));result.put("counts",countsWithSourceTimes(created,updated,linked,skipped,false,sourceTimeUpdates));return result;
    }
    private int saveSourceRegistrationTime(Plan plan,RegistrationPlan registration,Long participantId) {
        var instant=SourceRegistrationTime.parse(registration.reg.registeredAt());
        if(instant==null || !sourceTimeNeeded(registration.reg,registration.mapping))return 0; // An older/missing clock never clears a known source instant.
        if(participantId==null)throw conflict("Source registration time requires its existing native participant binding");
        String value=instant.toString();
        return jdbc.update(config.updateMapping("UPDATE public.tagtog_crm_registration_links SET source_registered_at=?::timestamptz WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND registration_id=? AND participant_id=? AND source_registered_at IS DISTINCT FROM ?::timestamptz"),value,plan.scope.companyId(),plan.scope.pmsDatasetId(),plan.request.sourceProjectId(),registration.reg.registrationId(),participantId,value);
    }
    private Plan plan(ProjectConnectorRequest req,AppUser actor,boolean applying){
        var limit=config.limit();
        if(limit!=null)limit.payload(req,actor);
        validate(req,actor,applying);var s=config.scope();var p=new Plan(req,s);p.existing=project(s,req.sourceProjectId());
        long version=p.existing==null?0:num(p.existing,"version");
        if(req.expectedVersion()!=version)p.add("VERSION_CONFLICT","Project mapping changed; reload the link before applying");
        if(req.crmClientCompanyId()!=null && one("SELECT id FROM public.companies WHERE id=?",req.crmClientCompanyId())==null)p.add("CLIENT_NOT_FOUND","Selected CRM customer company does not exist");
        p.eventDesired=eventFields(req.project());
        p.eventId=p.existing==null?req.targetEventId():Long.valueOf(num(p.existing,"event_id"));p.eventManaged=p.existing==null?req.targetEventId()==null:bool(p.existing,"managed");
        if (p.existing == null) {
            var imported = one("SELECT id FROM public.events WHERE pms_import_dataset_id=? AND pms_event_id=?",
                    s.pmsDatasetId(), req.sourceProjectId());
            if (imported != null && !Objects.equals(p.eventId, num(imported, "id")))
                p.add("PROJECT_ALREADY_IMPORTED", "Choose the CRM event already imported from this PMS project.");
            if (p.eventId != null && one("SELECT id FROM public.events WHERE id=? AND pms_import_dataset_id IS NOT NULL " +
                    "AND (pms_import_dataset_id<>? OR pms_event_id<>?)", p.eventId, s.pmsDatasetId(), req.sourceProjectId()) != null)
                p.add("EVENT_ALREADY_LINKED", "This CRM event was imported from a different PMS project.");
        }
        if(p.existing!=null){
            if(!s.datasetId().equals(p.existing.get("crm_dataset_id")) || !s.emsDatasetId().equals(p.existing.get("ems_dataset_id")))p.add("DATASET_CHANGED","Project source/target datasets changed");
            if(req.targetEventId()!=null && !req.targetEventId().equals(p.eventId))p.add("EVENT_BINDING_IMMUTABLE","A linked CRM event cannot be replaced");
            if(req.emsEventId()!=null && req.emsEventId()!=num(p.existing,"ems_event_id"))p.add("EMS_BINDING_IMMUTABLE","A linked EMS event cannot be replaced");
            if(!Objects.equals(req.crmClientCompanyId(),nullableNumber(p.existing.get("client_company_id"))))p.add("CLIENT_BINDING_IMMUTABLE","The selected CRM customer company cannot be replaced");
        }
        if(p.eventId!=null){
            if (!ProjectConnectorEventService.canSyncEvent(actor, p.eventId))
                throw new TagtogException(403, "CONNECTOR_EVENT_ACCESS_DENIED", "Current CRM access does not allow syncing this event");
            if(applying)lock("events",p.eventId);
            p.eventCurrent=event(p.eventId);
            if(p.eventCurrent==null)p.add("EVENT_MISSING","Selected or mapped CRM event does not exist");
            else if(p.existing!=null && p.eventManaged && !p.eventCurrent.equals(node(p.existing.get("event_snapshot"))))p.add("EVENT_EDITED","A managed CRM event was edited; resolve it before syncing");
            var other=one("SELECT pms_project_id FROM public.tagtog_crm_project_links WHERE company_id=? AND event_id=? AND NOT (pms_dataset_id=? AND pms_project_id=?)",s.companyId(),p.eventId,s.pmsDatasetId(),req.sourceProjectId());
            if(other!=null)p.add("EVENT_ALREADY_LINKED","Selected CRM event is already linked to another PMS project");
        }else{
            var names=jdbc.queryForList("SELECT id FROM public.events WHERE lower(btrim(name))=lower(?) ORDER BY id",req.project().name().trim());
            if(!names.isEmpty())p.add("EVENT_MATCH_REQUIRES_LINK","A CRM event with this name already exists; select its identity explicitly");
        }
        p.destination=p.eventCurrent==null?req.destination():exactDestination(p.eventCurrent.path("sync_destination").asText(null));
        if(p.eventId!=null && p.destination==null)p.add("DESTINATION_REQUIRED","Classify the selected CRM event before linking it");
        if(p.eventId==null && p.destination==null)p.add("DESTINATION_REQUIRED","Choose COMPANY or PARTICIPANT for the new CRM event");
        if(req.destination()!=null && p.eventId!=null && !req.destination().equals(p.destination))p.add("DESTINATION_MISMATCH","A selected CRM event keeps its stored classification");
        if(p.existing!=null && p.existing.get("destination")!=null && !Objects.equals(p.destination,p.existing.get("destination")))p.add("DESTINATION_BINDING_CHANGED","The linked CRM event classification changed; review the relationship");
        set((ObjectNode)p.eventDesired,"sync_destination",p.destination);
        if("PARTICIPANT".equals(p.destination)&&req.crmClientCompanyId()!=null)p.add("PARTICIPANT_COMPANY_FORBIDDEN","Participant profiles keep institution text instead of a company-master link");
        if(req.emsEventId()!=null && one("SELECT pms_project_id FROM public.tagtog_crm_project_links WHERE company_id=? AND ems_dataset_id=? AND ems_event_id=? AND NOT (pms_dataset_id=? AND pms_project_id=?)",s.companyId(),s.emsDatasetId(),req.emsEventId(),s.pmsDatasetId(),req.sourceProjectId())!=null)p.add("EMS_EVENT_ALREADY_LINKED","EMS event is already linked to another PMS project");
        Map<String,Long> decisions=new HashMap<>();for(var d:req.contactLinks())decisions.put(d.sourcePersonKey(),d.contactId());
        Set<Long> selectedContacts=new HashSet<>();Map<String,List<PersonPlan>> sourceEmails=new HashMap<>();
        for(var r:req.registrations()){
            String key=personKey(req.emsEventId(),r);var person=new PersonPlan(key,r);p.people.put(key,person);
            person.mapping=one("SELECT * FROM public.tagtog_crm_person_links WHERE company_id=? AND ems_dataset_id=? AND source_person_key=? AND destination=?",s.companyId(),s.emsDatasetId(),key,p.destination);
            Long decision=decisions.remove(key);
            person.contactId=person.mapping==null?decision:Long.valueOf(num(person.mapping,"database_id"));person.managed=person.mapping!=null && bool(person.mapping,"managed");
            if(person.mapping!=null && decision!=null && !decision.equals(person.contactId))p.personConflict("PERSON_BINDING_IMMUTABLE","The EMS person is already linked to another CRM contact",person);
            if(person.contactId!=null){
                if(applying)lock("databases",person.contactId);
                person.profileCurrent=profile(person.contactId);
                if(person.profileCurrent==null)p.personConflict("CONTACT_MISSING","Selected or mapped CRM contact does not exist",person);
                else if(!person.profileCurrent.path("is_active").asBoolean(false))p.personConflict("CONTACT_INACTIVE","An inactive CRM contact cannot be reactivated by sync",person);
                else if(!Objects.equals(p.destination,exactDestination(person.profileCurrent.path("database_destination").asText(null))))p.personConflict("CONTACT_DESTINATION_MISMATCH","Select a CRM profile from the event classification",person);
                if(!selectedContacts.add(person.contactId))p.personConflict("DUPLICATE_EVENT_CONTACT","Two registrations cannot map to the same CRM event contact",person);
                if(person.managed && person.profileCurrent!=null){
                    var previous=node(person.mapping.get("profile_snapshot"));
                    if(!person.profileCurrent.equals(previous))p.personConflict("CONTACT_EDITED","A managed CRM contact was edited; resolve it before syncing",person);
                    person.profileDesired=profileFields(r,p.destination,previous,req.crmClientCompanyId(),actor);
                    person.emailId=nullableNumber(person.mapping.get("email_id"));
                    if(person.emailId!=null){if(applying)lock("database_emails",person.emailId);person.emailCurrent=emailRow(person.emailId);if(person.emailCurrent==null || !person.emailCurrent.equals(node(person.mapping.get("email_snapshot"))))p.personConflict("EMAIL_EDITED","A managed CRM email was edited; resolve it before syncing",person);}
                }
            }
            String email=email(r.email());
            if(!email.isEmpty()){
                var matches=jdbc.queryForList("SELECT DISTINCT d.id,concat_ws(' ',d.first_name,d.last_name) AS name,e.email,d.is_active AS active FROM public.database_emails e JOIN public.databases d ON d.id=e.database_id WHERE lower(btrim(e.email))=? AND d.database_destination=? AND e.database_destination=? ORDER BY d.id",email,p.destination,p.destination);
                var candidate=new LinkedHashMap<String,Object>();candidate.put("sourcePersonKey",key);candidate.put("registrationId",r.registrationId());candidate.put("email",email);candidate.put("contacts",matches);if(!matches.isEmpty())p.candidates.add(candidate);
                if(person.contactId==null && !matches.isEmpty())p.personConflict("CONTACT_MATCH_REQUIRES_LINK","Email matches an existing CRM contact; choose its identity explicitly",person);
                if(person.managed && matches.stream().anyMatch(row->num(row,"id")!=person.contactId))p.personConflict("EMAIL_MATCH_CONFLICT","Source email belongs to another CRM contact",person);
                sourceEmails.computeIfAbsent(email,k->new ArrayList<>()).add(person);
            }
            if(person.contactId==null)person.profileDesired=profileFields(r,p.destination,null,req.crmClientCompanyId(),actor);
            var registration=new RegistrationPlan(r,person);p.registrations.add(registration);registration.mapping=one("SELECT * FROM public.tagtog_crm_registration_links WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=? AND registration_id=?",s.companyId(),s.pmsDatasetId(),req.sourceProjectId(),r.registrationId());
            registration.desired=statusFields(r);
            if(registration.mapping!=null){
                if(registration.mapping.get("destination")!=null&&!Objects.equals(p.destination,registration.mapping.get("destination")))p.personConflict("REGISTRATION_DESTINATION_CHANGED","The registration classification changed; review its native link",person);
                if(!key.equals(registration.mapping.get("source_person_key")))p.personConflict("REGISTRATION_BINDING_IMMUTABLE","Registration person identity changed",person);
                registration.participantId=num(registration.mapping,"participant_id");registration.managed=bool(registration.mapping,"managed");if(applying)lock("event_participants",registration.participantId);registration.current=participant(registration.participantId);
                var row=one("SELECT event_id,database_id FROM public.event_participants WHERE id=?",registration.participantId);
                if(row==null || p.eventId==null || num(row,"event_id")!=p.eventId || person.contactId==null || num(row,"database_id")!=person.contactId)p.personConflict("PARTICIPANT_BINDING_CHANGED","Mapped participant no longer belongs to the linked event and contact",person);
                if(registration.managed && !participantOwnedEqual(registration.current,node(registration.mapping.get("participant_snapshot"))))p.personConflict("PARTICIPANT_EDITED","A managed CRM participant was edited; resolve it before syncing",person);
                if(registration.managed && registration.current!=null)registration.desired=statusFields(r,registration.current);
            }else if(p.eventId!=null && person.contactId!=null){var row=one("SELECT id FROM public.event_participants WHERE event_id=? AND database_id=?",p.eventId,person.contactId);if(row!=null){registration.participantId=num(row,"id");registration.managed=false;}}
        }
        if(!decisions.isEmpty())p.add("UNKNOWN_CONTACT_DECISION","A contact selection does not belong to this roster");
        for(var group:sourceEmails.values())if(group.size()>1 && group.stream().anyMatch(person->person.contactId==null))for(var person:group){p.personConflict("DUPLICATE_SOURCE_EMAIL","Several source people share this email; select existing CRM contacts explicitly",person);if(p.candidates.stream().noneMatch(c->person.key.equals(c.get("sourcePersonKey")))){var c=new LinkedHashMap<String,Object>();c.put("sourcePersonKey",person.key);c.put("registrationId",person.reg.registrationId());c.put("email",email(person.reg.email()));c.put("contacts",List.of());p.candidates.add(c);}}
        p.payloadHash=payloadHash(req,p.destination);
        if(limit!=null){
            if(p.existing==null || p.eventManaged || !"PARTICIPANT".equals(p.destination)
                || !Objects.equals(p.eventId,limit.crmEvent()) || p.registrations.size()!=1) throw ScopedSync.denied();
            var row=p.registrations.get(0);
            if(row.mapping==null || row.person.mapping==null || !Objects.equals(row.participantId,limit.participant())
                || !Objects.equals(row.person.contactId,limit.contact()) || !Objects.equals(row.person.key,limit.personKey())) throw ScopedSync.denied();
        }
        return p;
    }
    private Object previewView(Plan p){
        int create=p.eventId==null?1:0,update=0,link=p.existing==null&&p.eventId!=null?1:0,skip=0;
        for(var person:p.people.values())if(person.mapping==null){if(person.contactId==null)create+=email(person.reg.email()).isEmpty()?1:2;else link++;}else if(person.managed){if(!Objects.equals(person.profileCurrent,person.profileDesired))update++;if(person.emailId==null&&!email(person.reg.email()).isEmpty())create++;else if(person.emailId!=null&&!email(person.reg.email()).isEmpty()&&person.emailCurrent!=null&&!email(person.reg.email()).equals(person.emailCurrent.path("email").asText()))update++;}else skip++;
        for(var r:p.registrations)if(r.mapping==null){if(r.participantId==null)create++;else link++;}else if(r.managed&&!Objects.equals(r.current,r.desired))update++;else skip++;
        int sourceTimes=(int)p.registrations.stream().filter(r->sourceTimeNeeded(r.reg,r.mapping)).count();
        boolean businessNoop=p.conflicts.isEmpty()&&p.existing!=null&&p.payloadHash.equals(p.existing.get("payload_hash"));
        var result=new LinkedHashMap<String,Object>();result.put("companyId",p.scope.companyId());result.put("datasetId",p.scope.datasetId());result.put("eventId",p.eventId);result.put("destination",p.destination);result.put("crmClientCompanyId",p.existing==null?p.request.crmClientCompanyId():nullableNumber(p.existing.get("client_company_id")));result.put("version",p.existing==null?0:num(p.existing,"version"));result.put("canApply",p.conflicts.isEmpty());result.put("conflicts",p.conflicts);result.put("candidates",p.candidates);result.put("counts",businessNoop?countsWithSourceTimes(0,0,0,p.request.registrations().size(),sourceTimes==0,sourceTimes):countsWithSourceTimes(create,update,link,skip,false,sourceTimes));return result;
    }
    static boolean sourceTimeNeeded(Registration registration,Map<String,Object> mapping){
        var desired=SourceRegistrationTime.parse(registration.registeredAt());if(desired==null)return false;
        Object current=mapping==null?null:mapping.get("source_registered_at");if(current==null)return true;
        var existing=current instanceof java.time.OffsetDateTime offset?offset.toInstant():current instanceof java.sql.Timestamp stamp?stamp.toInstant():current instanceof java.time.Instant instant?instant:null;
        if(existing==null)throw new TagtogException(503,"SOURCE_TIME_INVALID","Stored source registration instant has an unsupported type");
        return !desired.equals(existing);
    }
    static void validate(ProjectConnectorRequest r,AppUser actor,boolean applying){
        if(r==null || actor==null || actor.getId()==null || actor.getId()<=0 || r.sourceProjectId()==null || r.sourceProjectId()<=0 || r.expectedVersion()==null || r.expectedVersion()<0 || r.sourceHash()==null || !r.sourceHash().matches("[0-9a-f]{64}"))throw invalid("Project, source hash and integer version are required");
        if(r.registrations()==null||r.contactLinks()==null||r.registrations().size()>2000||r.contactLinks().size()>2000)throw invalid("A bounded roster and contact selections are required");
        if(r.emsEventId()==null){if(applying||!r.registrations().isEmpty())throw invalid("EMS event is required for apply or a nonempty roster");}else if(r.emsEventId()<=0)throw invalid("EMS event identity must be positive");
        if((r.targetEventId()!=null&&r.targetEventId()<=0)||(r.crmClientCompanyId()!=null&&r.crmClientCompanyId()<=0)||r.project()==null)throw invalid("Invalid selected target identity or project");
        if(r.destination()!=null && exactDestination(r.destination())==null)throw invalid("Destination must be COMPANY or PARTICIPANT");
        required(r.project().name(),255,"Project name");
        try{LocalDate start=LocalDate.parse(r.project().dateStart()),end=LocalDate.parse(r.project().dateEnd());if(end.isBefore(start)||start.getYear()<1||end.getYear()>9999)throw new IllegalArgumentException();}catch(RuntimeException ex){throw invalid("Project dates must be ordered ISO local dates");}
        Set<Long> ids=new HashSet<>();Set<String> people=new HashSet<>(),decisions=new HashSet<>();
        for(var reg:r.registrations()){
            if(reg==null||reg.registrationId()==null||reg.registrationId()<=0||(reg.participantId()!=null&&reg.participantId()<=0))throw invalid("Invalid source registration or participant identity");
            if(!ids.add(reg.registrationId())||!people.add(personKey(r.emsEventId(),reg)))throw conflict("Duplicate registration or source person identity");
            required(reg.fullName(),255,"Registrant name");bounded(reg.email(),254);bounded(reg.phone(),50);bounded(reg.jobTitle(),255);bounded(reg.company(),255);bounded(reg.industry(),255);bounded(reg.institutionName(),255);bounded(reg.participantCategory(),32);validateOrganization(reg.organization());
            if(!email(reg.email()).isEmpty()&&(!email(reg.email()).matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")||domain(email(reg.email())).length()>100))throw invalid("Registrant email is invalid or exceeds native domain length");
            if(!Set.of("PENDING","ACCEPTED","DECLINED").contains(reg.status()==null?"":reg.status()))throw invalid("Unknown registration status");
            SourceRegistrationTime.parse(reg.registeredAt());
            if(reg.attendance()!=null){
                var a=reg.attendance();if(!Set.of("ABSENT","PRESENT","CHECKED_OUT").contains(a.status()==null?"":a.status()))throw invalid("Unknown attendance status");
                var in=instant(a.checkedInAt());var out=instant(a.checkedOutAt());
                if(!"ABSENT".equals(a.status())&&(in==null||"DECLINED".equals(reg.status())))throw invalid("Present attendance requires a valid nondeclined check-in");
                if("CHECKED_OUT".equals(a.status())&&(out==null||out.isBefore(in)))throw invalid("Check-out must follow check-in");
            }
        }
        for(var d:r.contactLinks())if(d==null||d.contactId()==null||d.contactId()<=0||d.sourcePersonKey()==null||!people.contains(d.sourcePersonKey())||!decisions.add(d.sourcePersonKey()))throw invalid("Invalid or repeated contact selection");
    }
    static String personKey(Long eventId,Registration r){return r.participantId()!=null?"participant:"+r.participantId():"event:"+eventId+":registration:"+r.registrationId();}
    static ObjectNode statusFields(Registration r){return statusFields(r,null);}
    static ObjectNode statusFields(Registration r,JsonNode current){
        boolean present=r.attendance()!=null&&!"ABSENT".equals(r.attendance().status())&&r.attendance().checkedInAt()!=null;
        String confirmation=current==null?"pending":current.path("confirmation_status").asText("pending");
        String preApproval=current==null?"pending":current.path("pre_event_approval_status").asText("pending");
        var result=new ObjectMapper().createObjectNode();result.put("participant_status","DECLINED".equals(r.status())?"unable_to_attend":present?"confirm":"registered");result.put("attendance_status",present?"attended":"registered");result.put("confirmation_status",confirmation);result.put("pre_event_approval_status",preApproval);
        // No attendance in a permitted snapshot means unknown, not absent. Keep imported history.
        // The caller still rejects drift against the last managed snapshot before any native write.
        if(r.attendance()==null && current!=null){
            result.put("attendance_status",current.path("attendance_status").asText("registered"));
            if(!"DECLINED".equals(r.status())&&"attended".equals(current.path("attendance_status").asText())&&"confirm".equals(current.path("participant_status").asText()))result.put("participant_status","confirm");
        }
        return result;
    }
    private String payloadHash(ProjectConnectorRequest req,String destination){var canonical=new LinkedHashMap<String,Object>();canonical.put("sourceHash",req.sourceHash());canonical.put("destination",destination);canonical.put("project",req.project());canonical.put("emsEventId",req.emsEventId());canonical.put("registrations",req.registrations().stream().sorted(Comparator.comparing(Registration::registrationId)).map(r->SourceRegistrationTime.legacyRegistration(json,r)).toList());return ProjectConnectorConfig.sha(text(json.valueToTree(canonical)));}
    private Map<String,Object> project(ProjectConnectorConfig.Scope s,long id){return one("SELECT * FROM public.tagtog_crm_project_links WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=?",s.companyId(),s.pmsDatasetId(),id);}
    private LinkedHashMap<String,Object> view(ProjectConnectorConfig.Scope s,Map<String,Object> row){var result=new LinkedHashMap<String,Object>();result.put("companyId",s.companyId());result.put("datasetId",s.datasetId());result.put("eventId",num(row,"event_id"));result.put("destination",row.get("destination"));result.put("crmClientCompanyId",nullableNumber(row.get("client_company_id")));result.put("version",num(row,"version"));result.put("managed",bool(row,"managed"));result.put("sourceHash",row.get("source_hash"));return result;}
    JsonNode event(long id){return snapshot("SELECT jsonb_build_object('name',name,'date_start',date_start,'date_end',date_end,'sync_destination',sync_destination) AS snapshot FROM public.events WHERE id=?",id);}
    JsonNode profile(long id){return snapshot("SELECT jsonb_build_object('first_name',first_name,'last_name',last_name,'mobile_phone',mobile_phone,'job_title',job_title,'company_id',company_id,'is_active',is_active,'created_by_user_id',created_by_user_id,'entry_method',entry_method,'database_destination',database_destination,'branch_id',branch_id,'institution_name',institution_name,'participant_category',participant_category,'organization_group_name',organization_group_name,'organization_brand_name',organization_brand_name,'organization_address',organization_address,'organization_office_phone',organization_office_phone,'organization_industry',organization_industry,'organization_size_revenue',organization_size_revenue,'organization_size_employee',organization_size_employee,'organization_branch_name',organization_branch_name,'organization_postal_code',organization_postal_code,'organization_website',organization_website) AS snapshot FROM public.databases WHERE id=?",id);}
    JsonNode emailRow(long id){return snapshot("SELECT jsonb_build_object('email',email,'email_type',email_type,'database_id',database_id,'is_primary',is_primary,'is_verified',is_verified,'is_corporate',is_corporate,'database_destination',database_destination) AS snapshot FROM public.database_emails WHERE id=?",id);}
    JsonNode participant(long id){return snapshot("SELECT jsonb_build_object('participant_status',participant_status,'attendance_status',attendance_status,'confirmation_status',confirmation_status,'pre_event_approval_status',pre_event_approval_status) AS snapshot FROM public.event_participants WHERE id=?",id);}
    private JsonNode snapshot(String sql,long id){var row=one(sql,id);return row==null?null:node(row.get("snapshot"));}
    private static ObjectNode eventFields(Project p){var result=new ObjectMapper().createObjectNode();result.put("name",p.name().trim());result.put("date_start",p.dateStart());result.put("date_end",p.dateEnd());return result;}
    private static final List<String> ORGANIZATION_COLUMNS=List.of("organization_group_name","organization_brand_name","organization_address","organization_office_phone","organization_industry","organization_size_revenue","organization_size_employee","organization_branch_name","organization_postal_code","organization_website");
    private static final List<String> PROFILE_WRITES;
    static {var fields=new ArrayList<>(List.of("first_name","last_name","mobile_phone","job_title","institution_name","participant_category"));fields.addAll(ORGANIZATION_COLUMNS);PROFILE_WRITES=List.copyOf(fields);}
    static String exactDestination(String value){return "COMPANY".equals(value)||"PARTICIPANT".equals(value)?value:null;}
    static void validateOrganization(Organization value){if(value==null)return;bounded(value.groupName(),255);bounded(value.brandName(),255);bounded(value.address(),4000);bounded(value.officePhone(),50);bounded(value.industry(),100);bounded(value.sizeRevenue(),100);bounded(value.sizeEmployee(),100);bounded(value.branchName(),255);bounded(value.postalCode(),20);bounded(value.website(),2000);}
    static ObjectNode profileFields(Registration r,String destination,JsonNode previous,Long clientCompany,AppUser actor){
        ObjectNode result=previous==null?new ObjectMapper().createObjectNode():((ObjectNode)previous).deepCopy();
        if(previous==null){if("COMPANY".equals(destination)&&clientCompany!=null)result.put("company_id",clientCompany);else result.putNull("company_id");result.putNull("branch_id");result.put("database_destination",destination);result.put("is_active",true);result.put("created_by_user_id",actor.getId());result.put("entry_method","integration");result.putNull("institution_name");result.putNull("participant_category");for(String key:ORGANIZATION_COLUMNS)result.putNull(key);}
        set(result,"first_name",r.fullName().trim());set(result,"last_name","");set(result,"mobile_phone",clean(r.phone()));set(result,"job_title",clean(r.jobTitle()));
        if("PARTICIPANT".equals(destination)){
            if(r.institutionName()!=null)set(result,"institution_name",clean(r.institutionName()));else if(previous==null&&r.company()!=null)set(result,"institution_name",clean(r.company()));
            if(r.participantCategory()!=null)set(result,"participant_category",clean(r.participantCategory()));
            Organization org=r.organization();
            if(org!=null){String[] values={org.groupName(),org.brandName(),org.address(),org.officePhone(),org.industry(),org.sizeRevenue(),org.sizeEmployee(),org.branchName(),org.postalCode(),org.website()};for(int i=0;i<values.length;i++)if(values[i]!=null)set(result,ORGANIZATION_COLUMNS.get(i),clean(values[i]));}
            else if(previous==null&&r.industry()!=null)set(result,"organization_industry",clean(r.industry()));
        }
        return result;
    }
    private static Object value(JsonNode node,String key){JsonNode v=node.get(key);return v==null||v.isNull()?null:v.isIntegralNumber()?v.longValue():v.isBoolean()?v.booleanValue():v.asText();}
    private long insertProfile(JsonNode profile,AppUser actor){var columns=new ArrayList<>(PROFILE_WRITES);columns.addAll(List.of("company_id","branch_id","database_destination"));var values=new ArrayList<Object>();for(String key:columns)values.add(value(profile,key));values.add(actor.getId());return insert("INSERT INTO public.databases("+String.join(",",columns)+",database_type,source,is_active,created_by_user_id,entry_method,created_at,updated_at) VALUES ("+String.join(",",Collections.nCopies(columns.size(),"?"))+",'unknown','event_registration',true,?,'integration',LOCALTIMESTAMP,LOCALTIMESTAMP) RETURNING id",values.toArray());}
    private void updateProfile(long id,JsonNode profile){var values=new ArrayList<Object>();for(String key:PROFILE_WRITES)values.add(value(profile,key));values.add(id);jdbc.update("UPDATE public.databases SET "+String.join(",",PROFILE_WRITES.stream().map(key->key+"=?").toList())+",updated_at=LOCALTIMESTAMP WHERE id=?",values.toArray());}
    static boolean participantOwnedEqual(JsonNode current,JsonNode saved){if(current==null||saved==null)return Objects.equals(current,saved);return Objects.equals(current.get("participant_status"),saved.get("participant_status"))&&Objects.equals(current.get("attendance_status"),saved.get("attendance_status"));}
    private long insertEmail(long contact,String email,String destination){return insert("INSERT INTO public.database_emails(database_id,email,email_type,is_primary,is_verified,is_corporate,domain,database_destination,created_at) VALUES (?,?,'personal',true,false,false,?,?,LOCALTIMESTAMP) RETURNING id",contact,email,domain(email),destination);}
    private long insert(String sql,Object...args){Long id=jdbc.queryForObject(sql,Long.class,args);if(id==null)throw new IllegalStateException("Missing connector record identity");return id;}
    // Locks are acquired only by apply, inside its transaction, before checking the last-applied snapshot.
    // A native edit then either commits before this check (and conflicts) or waits until this sync commits.
    private void lock(String table,long id){one("SELECT id FROM public."+table+" WHERE id=? FOR UPDATE",id);}
    private Map<String,Object> one(String sql,Object...args){var rows=jdbc.queryForList(sql,args);if(rows.size()>1)throw conflict("Ambiguous existing connector record");return rows.isEmpty()?null:rows.get(0);}
    private JsonNode node(Object value){if(value==null)return null;try{return json.readTree(value.toString());}catch(Exception ex){throw new IllegalStateException("Invalid saved connector snapshot");}}
    private String text(JsonNode value){return value==null?null:value.toString();}
    private static long num(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static Long nullableNumber(Object value){return value==null?null:((Number)value).longValue();}
    private static boolean bool(Map<String,Object> row,String key){return Boolean.TRUE.equals(row.get(key));}
    static String email(String value){return value==null?"":value.trim().toLowerCase(Locale.ROOT);}
    private static String domain(String email){return email.substring(email.indexOf('@')+1);}
    private static String clean(String value){return value==null||value.trim().isEmpty()?null:value.trim();}
    private static void set(ObjectNode node,String key,String value){if(value==null)node.putNull(key);else node.put(key,value);}
    private static void required(String value,int max,String name){if(value==null||value.trim().isEmpty()||value.length()>max)throw invalid(name+" is required and must fit the target field");}
    private static void bounded(String value,int max){if(value!=null&&value.length()>max)throw invalid("Source text exceeds target field length");}
    private static java.time.Instant instant(String value){if(value==null||value.isBlank())return null;try{return OffsetDateTime.parse(value).toInstant();}catch(RuntimeException ex){throw invalid("Attendance timestamps require an ISO offset");}}
    private static Map<String,Object> counts(int created,int updated,int linked,int skipped,boolean noOp){return Map.of("created",created,"updated",updated,"linked",linked,"skipped",skipped,"noOp",noOp);}
    private static Map<String,Object> countsWithSourceTimes(int created,int updated,int linked,int skipped,boolean noOp,int sourceTimes){var value=new LinkedHashMap<String,Object>(counts(created,updated,linked,skipped,noOp));value.put("sourceRegisteredAtUpdates",sourceTimes);return value;}
    private static TagtogException invalid(String message){return new TagtogException(400,"CONNECTOR_INVALID_SNAPSHOT",message);}
    private static TagtogException conflict(String message){return new TagtogException(409,"CONNECTOR_CONFLICT",message);}
    private static class Plan {
        final ProjectConnectorRequest request;final ProjectConnectorConfig.Scope scope;Map<String,Object> existing;Long eventId;boolean eventManaged;JsonNode eventCurrent,eventDesired;String payloadHash,destination;
        final Map<String,PersonPlan> people=new LinkedHashMap<>();final List<RegistrationPlan> registrations=new ArrayList<>();final List<Map<String,Object>> conflicts=new ArrayList<>(),candidates=new ArrayList<>();
        Plan(ProjectConnectorRequest request,ProjectConnectorConfig.Scope scope){this.request=request;this.scope=scope;}
        void add(String code,String message){conflicts.add(new LinkedHashMap<>(Map.of("code",code,"message",message)));}
        void personConflict(String code,String message,PersonPlan person){var c=new LinkedHashMap<String,Object>();c.put("code",code);c.put("message",message);c.put("sourcePersonKey",person.key);c.put("registrationId",person.reg.registrationId());conflicts.add(c);}
    }
    private static class PersonPlan {final String key;final Registration reg;Map<String,Object> mapping;Long contactId,emailId;boolean managed;JsonNode profileCurrent,profileDesired,emailCurrent;PersonPlan(String key,Registration reg){this.key=key;this.reg=reg;}}
    private static class RegistrationPlan {final Registration reg;final PersonPlan person;Map<String,Object> mapping;Long participantId;boolean managed=true;JsonNode current,desired;RegistrationPlan(Registration reg,PersonPlan person){this.reg=reg;this.person=person;}}
}
