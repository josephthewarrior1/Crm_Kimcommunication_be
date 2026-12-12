package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.service.AuditLogService;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.UUID;

@Service
public class ProjectImportService {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final AuditLogService audit;

    public ProjectImportService(JdbcTemplate db, ObjectMapper json, AuditLogService audit) {
        this.db = db;
        this.json = json;
        this.audit = audit;
    }

    record Event(long id, UUID source, String hash, String name, LocalDate start, LocalDate end, String destination, String notes, String addOn) {
        static Event read(ResultSet row, int index) throws SQLException {
            return new Event(row.getLong("id"), row.getObject("pms_import_dataset_id", UUID.class),
                    row.getString("pms_import_hash"), row.getString("name"), row.getObject("date_start", LocalDate.class),
                    row.getObject("date_end", LocalDate.class), row.getString("sync_destination"), row.getString("notes"), row.getString("pms_import_add_on"));
        }
    }

    public record Review(long companyId, UUID datasetId, long sourceProjectId, Long eventId,
                         String destination, String action, String expectedState) {}

    // Caller owns one office-bound transaction including authorization, preview/apply, event and audit.
    Review review(ProjectConnectorConfig.ImportScope scope, ProjectImportRequest req, AppUser actor, boolean apply) {
        if (!scope.pmsDatasetId().equals(req.sourceDatasetId()))
            throw new TagtogException(403, "PROJECT_IMPORT_DATASET_DENIED", "The PMS dataset does not belong to this office.");
        if (apply) {
            // Share the office lock with the traditional full connector, including first-bind races.
            db.execute("SELECT pg_advisory_xact_lock(18447," + Long.hashCode(scope.companyId()) + ")");
        }
        var links = db.queryForList("SELECT event_id FROM public.tagtog_crm_project_links " +
                "WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=?",
                scope.companyId(), scope.pmsDatasetId(), req.sourceProjectId());
        if (!links.isEmpty()) throw conflict("This project already has a full sync link. Open its linked CRM event.");
        var events = db.query("""
                SELECT id,pms_import_dataset_id,pms_import_hash,name,date_start,date_end,sync_destination,notes,pms_import_add_on
                FROM public.events WHERE pms_event_id=?
                """ + (apply ? " FOR UPDATE" : ""), Event::read, req.sourceProjectId());
        if (events.size() > 1) throw conflict("Multiple events claim this project.");
        Event event = events.isEmpty() ? null : events.get(0);
        String desired = hash(req.name(), req.dateStart(), req.dateEnd(), req.destination());
        String oldNotes = event == null ? null : event.notes();
        String previousAddOn = event == null ? null : event.addOn();
        boolean addOnChanged = !req.addOn().equals(previousAddOn);
        String notes = addOnChanged ? packageNotes(oldNotes, req.addOn()) : oldNotes;
        String action = "CREATE";
        Long eventId = null;
        if (event != null) {
            eventId = event.id();
            if (!ProjectConnectorEventService.canSyncEvent(actor, eventId))
                throw new TagtogException(403, "PROJECT_IMPORT_EVENT_DENIED", "You do not have access to the linked CRM event.");
            if (!scope.pmsDatasetId().equals(event.source()))
                throw conflict("An existing binding has a different or unverified PMS dataset.");
            if (!req.destination().equals(event.destination()))
                throw conflict("This CRM event keeps its original event type.");
            if (!hash(event.name(), event.start(), event.end(), event.destination()).equals(event.hash()))
                throw conflict("The imported CRM fields have been edited. Review the local event before importing again.");
            action = desired.equals(event.hash()) && !addOnChanged ? "EXISTING" : "UPDATE";
        }
        String state = hash(scope.companyId(), scope.datasetId(), req.sourceDatasetId(), req.sourceProjectId(),
                actor.getId(), desired, req.addOn(), eventId, oldNotes, previousAddOn, event == null ? null : event.hash());
        if (apply && !"EXISTING".equals(action)) {
            if (!state.equals(req.expectedState())) {
                if (eventId != null) audit.recordSyncFailure(actor, eventId, AuditLogService.SyncSource.PMS);
                throw conflict("The preview changed. Review this project again.");
            }
            if (event == null) {
                eventId = db.queryForObject("""
                        INSERT INTO public.events(name,event_type,date_start,date_end,target_participants,sync_destination,
                            pms_event_id,pms_import_dataset_id,pms_import_hash,notes,pms_import_add_on,created_at,updated_at)
                        VALUES (?,'other',?,?,0,?,?,?,?,?,?,LOCALTIMESTAMP,LOCALTIMESTAMP) RETURNING id
                        """, Long.class, req.name(), req.dateStart(), req.dateEnd(), req.destination(),
                        req.sourceProjectId(), req.sourceDatasetId(), desired, notes, req.addOn());
                if (actor.getRoles().contains(Role.MANAGER) && !actor.getRoles().contains(Role.ADMIN)) {
                    db.update("INSERT INTO public.user_allowed_events(user_id,event_id) VALUES (?,?)", actor.getId(), eventId);
                }
            } else {
                db.update("UPDATE public.events SET name=?,date_start=?,date_end=?,pms_import_hash=?,notes=?,pms_import_add_on=?,updated_at=LOCALTIMESTAMP WHERE id=?",
                        req.name(), req.dateStart(), req.dateEnd(), desired, notes, req.addOn(), eventId);
            }
            audit.recordUserAction(actor, "TAGTOG_CONNECTOR", "IMPORT_PMS_PROJECT", eventId, req.name(),
                    action + " from PMS project " + req.sourceProjectId() + " (" + req.sourceDatasetId() + ")");
        }
        if (apply) audit.recordSync(actor, eventId, AuditLogService.SyncSource.PMS,
                "CREATE".equals(action) ? 1 : 0, "UPDATE".equals(action) ? 1 : 0, "EXISTING".equals(action) ? 1 : 0, 0, 0);
        return new Review(scope.companyId(), scope.datasetId(), req.sourceProjectId(), eventId, req.destination(), action, state);
    }

    static String packageNotes(String existing, String addOn) {
        String marker = "Package: " + addOn;
        if (existing == null || existing.isEmpty()) return marker;
        // Only the latest value may suppress an append. Earlier markers are import history.
        String tail = existing.stripTrailing();
        if (tail.equals(marker) || tail.endsWith(" | " + marker)) return existing;
        return existing + " | " + marker;
    }

    private String hash(Object... fields) {
        // Encode field boundaries and nulls unambiguously. LocalDate serialization is stable across both calls.
        try { return ProjectConnectorConfig.sha(json.writeValueAsString(Arrays.asList(fields))); }
        catch (JsonProcessingException error) { throw new IllegalStateException("Cannot encode project import snapshot.", error); }
    }

    private static TagtogException conflict(String message) {
        return new TagtogException(409, "PROJECT_IMPORT_CONFLICT", message);
    }
}
