package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only reverse lookup. It neither infers source identities nor creates missing links. */
@Service
@Transactional(readOnly = true)
public class ProjectConnectorEventService {
    private final JdbcTemplate jdbc;
    private final ProjectConnectorConfig config;

    public ProjectConnectorEventService(JdbcTemplate jdbc, ProjectConnectorConfig config) {
        this.jdbc = jdbc;
        this.config = config;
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
        if (jdbc.queryForList("SELECT id FROM public.events WHERE id=?", eventId).isEmpty())
            throw new TagtogException(404, "CONNECTOR_EVENT_NOT_FOUND", "CRM event was not found");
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
