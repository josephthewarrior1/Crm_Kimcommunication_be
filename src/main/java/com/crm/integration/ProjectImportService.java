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
import java.util.Objects;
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
        boolean automatic = "AUTO".equals(req.destination());
        var links = db.queryForList("SELECT event_id,crm_dataset_id FROM public.tagtog_crm_project_links " +
                "WHERE company_id=? AND pms_dataset_id=? AND pms_project_id=?",
                scope.companyId(), scope.pmsDatasetId(), req.sourceProjectId());
        if (!links.isEmpty() && !automatic) throw conflict("This project already has a full sync link. Open its linked CRM event.");
        var events = db.query("""
                SELECT id,pms_import_dataset_id,pms_import_hash,name,date_start,date_end,sync_destination,notes,pms_import_add_on
                FROM public.events WHERE pms_event_id=?
                """ + (apply ? " FOR UPDATE" : ""), Event::read, req.sourceProjectId());
        if (events.size() > 1) throw conflict("Multiple events claim this project.");
        Event event = events.isEmpty() ? null : events.get(0);
        if (event != null) checkAccess(actor, event.id());
        if (!links.isEmpty()) {
            var link = links.get(0);
            if (links.size() != 1 || !scope.datasetId().equals(link.get("crm_dataset_id")) ||
                    !(link.get("event_id") instanceof Number id) || id.longValue() <= 0 ||
                    event != null && (event.id() != id.longValue() ||
                            event.source() != null && !scope.pmsDatasetId().equals(event.source())))
                throw conflict("Hubungan event CRM dan proyek PMS berbeda. Periksa sumber event.");
            checkAccess(actor, id.longValue());
            // The three-way connector owns this event. A PMS-only sync must not alter its snapshot.
            return existing(scope, req, actor, id.longValue(), apply);
        }
        if (automatic) {
            if (event != null && !db.queryForList("SELECT event_id FROM public.tagtog_crm_project_links WHERE company_id=? AND event_id=?",
                    scope.companyId(), event.id()).isEmpty())
                throw conflict("Event CRM sudah terhubung ke sumber lain.");
            if (event == null || !req.name().equals(event.name())) {
                Long observed = matchingLegacyEvent(req, event, actor);
                if (observed != null) {
                    return existing(scope, req, actor, observed, apply);
                }
            }
            // A legacy ID is not proof of the dataset. Recognize an exact copy without adopting it.
            if (event != null && event.source() == null && event.hash() == null) {
                if (req.name().strip().replaceAll("\\s+", " ").equalsIgnoreCase(event.name().strip().replaceAll("\\s+", " "))
                        && Objects.equals(event.start(), req.dateStart()) && Objects.equals(event.end(), req.dateEnd())
                        && packageNotes(event.notes(), req.addOn()).equals(event.notes()))
                    return existing(scope, req, actor, event.id(), apply);
                throw conflict("Data event lama berbeda dari proyek PMS. Periksa pemetaan sebelum sinkronisasi.");
            }
        }
        // AUTO is a request mode, never a stored destination. Choose an event type in CRM before EMS import.
        String destination = automatic ? (event == null ? null : event.destination()) : req.destination();
        String desired = hash(req.name(), req.dateStart(), req.dateEnd(), destination);
        String oldNotes = event == null ? null : event.notes();
        String previousAddOn = event == null ? null : event.addOn();
        boolean addOnChanged = !req.addOn().equals(previousAddOn);
        String notes = addOnChanged ? packageNotes(oldNotes, req.addOn()) : oldNotes;
        String action = "CREATE";
        Long eventId = null;
        if (event != null) {
            eventId = event.id();
            if (!scope.pmsDatasetId().equals(event.source()))
                throw conflict("An existing binding has a different or unverified PMS dataset.");
            if (!Objects.equals(destination, event.destination()))
                throw conflict("This CRM event keeps its original event type.");
            String current = hash(event.name(), event.start(), event.end(), event.destination());
            // Classifying a previously unclassified event in CRM is not a change to the PMS source.
            if (!current.equals(event.hash()) && !hash(event.name(), event.start(), event.end(), null).equals(event.hash()))
                throw conflict("The imported CRM fields have been edited. Review the local event before importing again.");
            action = desired.equals(current) && !addOnChanged ? "EXISTING" : "UPDATE";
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
                        """, Long.class, req.name(), req.dateStart(), req.dateEnd(), destination,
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

    private static void checkAccess(AppUser actor, long eventId) {
        if (!ProjectConnectorEventService.canSyncEvent(actor, eventId))
            throw new TagtogException(403, "PROJECT_IMPORT_EVENT_DENIED", "You do not have access to the linked CRM event.");
    }

    // A name on its own is never a binding. Two hits are enough to reject an ambiguous match.
    private Long matchingLegacyEvent(ProjectImportRequest req, Event event, AppUser actor) {
        var matches = db.queryForList("""
                SELECT id, notes, (date_start=? AND date_end=?) AS matching_dates,
                    (pms_event_id IS NULL AND pms_import_dataset_id IS NULL
                    AND NOT EXISTS (SELECT 1 FROM public.tagtog_crm_project_links l WHERE l.event_id=e.id)) AS legacy
                FROM public.events e
                WHERE lower(btrim(regexp_replace(name,'[[:space:]]+',' ','g'))) =
                      lower(btrim(regexp_replace(?,'[[:space:]]+',' ','g')))
                  AND id <> ? LIMIT 2
                """, req.dateStart(), req.dateEnd(), req.name(), event == null ? 0L : event.id());
        if (matches.isEmpty()) return null;
        var row = matches.get(0);
        if (event == null && matches.size() == 1 && Boolean.TRUE.equals(row.get("legacy"))
                && row.get("id") instanceof Number id) {
            checkAccess(actor, id.longValue());
            if (req.dateStart() == null || req.dateEnd() == null || row.get("matching_dates") == null)
                throw conflict("Event CRM dengan nama yang sama sudah ada. Lengkapi tanggal mulai dan selesai di PMS dan CRM.");
            if (!Boolean.TRUE.equals(row.get("matching_dates")))
                throw conflict("Event CRM dengan nama yang sama memiliki tanggal berbeda dari proyek PMS. Periksa jadwal di kedua aplikasi.");
            if (!(row.get("notes") instanceof String notes) || !packageNotes(notes, req.addOn()).equals(notes))
                throw conflict("Event CRM dengan nama dan tanggal yang sama sudah ada. Periksa Add-on PMS karena paket di CRM berbeda atau belum tercatat.");
            return id.longValue();
        }
        throw conflict("Nama sudah digunakan event CRM lain. Periksa pemetaan proyek PMS.");
    }

    private Review existing(ProjectConnectorConfig.ImportScope scope, ProjectImportRequest req, AppUser actor, long id, boolean apply) {
        String state = hash(scope.companyId(), scope.datasetId(), req.sourceDatasetId(), req.sourceProjectId(),
                actor.getId(), req.name(), req.dateStart(), req.dateEnd(), req.addOn(), id, "EXISTING");
        if (apply && !state.equals(req.expectedState())) throw conflict("The preview changed. Review this project again.");
        return new Review(scope.companyId(), scope.datasetId(), req.sourceProjectId(), id, req.destination(), "EXISTING", state);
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
