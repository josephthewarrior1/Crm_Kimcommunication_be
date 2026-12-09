package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only reverse lookup. It neither infers source identities nor creates missing links. */
@Service
@Transactional(readOnly = true)
public class ProjectConnectorEventService {
    private final JdbcTemplate jdbc;
    private final ProjectConnectorConfig config;
    private final TagtogProperties login;

    public ProjectConnectorEventService(JdbcTemplate jdbc, ProjectConnectorConfig config, TagtogProperties login) {
        this.jdbc = jdbc;
        this.config = config;
        this.login = login;
    }

    public Map<String, Object> context(long eventId, AppUser actor) {
        var scope = config.scope();
        if (config.scoped) config.limit().event(eventId, actor);
        if (eventId <= 0) throw new TagtogException(400, "CONNECTOR_INVALID_EVENT", "Choose a valid CRM event");
        if (actor == null || actor.getId() == null || actor.getId() <= 0 || actor.getRoles() == null || actor.getRoles().isEmpty())
            throw new TagtogException(401, "TAGTOG_LOGIN_REQUIRED", "Sign in through TAGTOG to access CRM");
        // Match native EventController: ADMIN sees all events; every other role needs this exact event.
        if (!actor.getRoles().contains(Role.ADMIN)
                && (actor.getAllowedEventIds() == null || !actor.getAllowedEventIds().contains(eventId)))
            throw new TagtogException(403, "CONNECTOR_EVENT_ACCESS_DENIED", "Current CRM access does not include this event");
        requireEvent(eventId);
        var rows = jdbc.queryForList("SELECT crm_dataset_id,pms_project_id,ems_event_id,pms_dataset_id,ems_dataset_id,version,updated_at FROM public.tagtog_crm_project_links WHERE company_id=? AND event_id=?",
                scope.companyId(), eventId);
        if (rows.size() > 1) throw unavailable();
        var result = new LinkedHashMap<String, Object>();
        result.put("companyId", scope.companyId());
        result.put("datasetId", scope.datasetId());
        result.put("eventId", eventId);
        result.put("canSync", canSyncEvent(actor, eventId));
        result.put("canBindSource", actor.getRoles().contains(Role.ADMIN));
        result.put("linked", !rows.isEmpty());
        result.put("updatedAt", null);
        if (rows.isEmpty()) return result;
        var row = rows.get(0);
        if (!scope.datasetId().equals(row.get("crm_dataset_id"))
                || !scope.pmsDatasetId().equals(row.get("pms_dataset_id"))
                || !scope.emsDatasetId().equals(row.get("ems_dataset_id"))) throw unavailable();
        result.put("pmsProjectId", positive(row, "pms_project_id"));
        result.put("emsEventId", positive(row, "ems_event_id"));
        result.put("pmsDatasetId", scope.pmsDatasetId());
        result.put("emsDatasetId", scope.emsDatasetId());
        result.put("version", positive(row, "version"));
        result.put("updatedAt", timestamp(row.get("updated_at")));
        return result;
    }

    public record Pic(long userId, String name, String iamSubject) {}
    public record SyncPics(long companyId, UUID datasetId, long eventId, List<Pic> pics) {}

    public SyncPics syncPics(long eventId, AppUser actor) {
        var scope = config.scope();
        if (config.scoped) throw ScopedSync.denied();
        if (actor == null || actor.getId() == null || actor.getId() <= 0)
            throw new TagtogException(401, "TAGTOG_LOGIN_REQUIRED", "Sign in through TAGTOG to access CRM");
        if (actor.getRoles() == null || !actor.getRoles().contains(Role.ADMIN))
            throw new TagtogException(403, "CONNECTOR_ADMIN_REQUIRED", "Only a CRM administrator may configure sync PICs");
        requireEvent(eventId);
        // The owning clone defines the office boundary. EMS verifies source eligibility independently at save and sync.
        var pics = jdbc.query("""
                SELECT u.id, COALESCE(NULLIF(TRIM(u.full_name), ''), u.username) AS display_name, l.subject
                FROM public.user_allowed_events a
                JOIN public.app_users u ON u.id=a.user_id
                JOIN public.user_roles r ON r.user_id=u.id AND r.role='MANAGER'
                JOIN public.tagtog_identity_links l ON l.crm_user_id=u.id
                WHERE a.event_id=? AND l.issuer=? AND l.management_suspended=false AND l.link_version IS NOT NULL
                ORDER BY display_name, u.id
                """, (row, i) -> new Pic(row.getLong("id"), row.getString("display_name"), row.getString("subject")),
                eventId, login.issuer);
        return new SyncPics(scope.companyId(), scope.datasetId(), eventId, pics);
    }

    private void requireEvent(long eventId) {
        if (jdbc.queryForList("SELECT id FROM public.events WHERE id=?", eventId).isEmpty())
            throw new TagtogException(404, "CONNECTOR_EVENT_NOT_FOUND", "CRM event was not found");
    }

    static boolean canSyncEvent(AppUser actor, long eventId) {
        if (actor == null || actor.getRoles() == null) return false;
        return actor.getRoles().contains(Role.ADMIN) ||
                (actor.getRoles().contains(Role.MANAGER) && actor.getAllowedEventIds() != null &&
                        actor.getAllowedEventIds().contains(eventId));
    }

    private static long positive(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof Number number) || number.longValue() <= 0) throw unavailable();
        return number.longValue();
    }

    private static String timestamp(Object value) {
        Instant instant;
        if (value instanceof OffsetDateTime offset) instant = offset.toInstant();
        else if (value instanceof Timestamp sql) instant = sql.toInstant();
        else if (value instanceof Instant supplied) instant = supplied;
        else throw unavailable();
        return DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private static TagtogException unavailable() {
        return new TagtogException(503, "CONNECTOR_EVENT_CONTEXT_UNAVAILABLE", "The stored event links need review before synchronizing");
    }
}
