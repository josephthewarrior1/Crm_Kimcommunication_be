package com.crm.tagtog;

import com.crm.domain.Role;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class TagtogRoleManagementService {
    private static final String CAPABILITY = "roles";
    private static final String EVENT_SCOPE = "allowedEventIds";
    private static final String LINK_QUERY = """
            SELECT l.id, l.crm_user_id, l.link_version
            FROM public.tagtog_identity_links l
            WHERE l.issuer = ? AND l.subject = ?
              AND EXISTS (SELECT 1 FROM public.app_users u WHERE u.id = l.crm_user_id)
            """;
    private static final List<Option> ROLE_OPTIONS = List.of(
            new Option(Role.ADMIN.name(), "Administrator CRM"),
            new Option(Role.MANAGER.name(), "Manager"),
            new Option(Role.USER.name(), "User"));
    private static final Set<String> VALID_ROLES = Set.of(Role.ADMIN.name(), Role.MANAGER.name(), Role.USER.name());

    private final TagtogProperties config;
    private final JdbcTemplate db;

    public TagtogRoleManagementService(TagtogProperties config, JdbcTemplate db) {
        this.config = config;
        this.db = db;
    }

    public record Option(String value, String label) {}
    public record Field(String key, String label, String type, List<Option> options, String hint) {}
    public record Permissions(String version, List<Field> fields, Map<String, List<String>> values) {}

    private record Target(long linkId, long nativeUserId, String linkVersion) {}
    private record NativePermissions(List<String> roles, List<Long> events) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Permissions read(String authorization, String company, String actor, String subject) {
        authorize(authorization, company, actor);
        positiveId(subject);
        requireOwnedDataset();
        Target target = target(subject, false);
        return record(target, readNative(target.nativeUserId()), eventOptions());
    }

    @Transactional
    public Permissions replace(String authorization, String company, String actor, String subject, JsonNode input) {
        long actorId = authorize(authorization, company, actor);
        if (actorId == positiveId(subject)) {
            throw new TagtogException(403, "CRM_SELF_MANAGEMENT_DENIED", "You cannot change your own CRM permissions");
        }
        requireOwnedDataset();
        Target target = target(subject, true);
        NativePermissions current = readNative(target.nativeUserId());
        String version = version(target, current);
        if (input == null || !input.isObject() || input.size() != 2
                || !input.path("version").isTextual() || !input.path("version").asText().matches("[a-f0-9]{64}")) {
            throw invalid();
        }
        if (!version.equals(input.path("version").asText())) {
            throw new TagtogException(409, "CRM_PERMISSIONS_STALE", "CRM permissions changed. Refresh and try again");
        }
        JsonNode values = input.path("values");
        if (!values.isObject() || values.size() != 2) throw invalid();
        Set<String> requestedRoles = strings(values.path(CAPABILITY));
        if (!VALID_ROLES.containsAll(requestedRoles)) throw invalid();

        List<Long> requestedEvents = new ArrayList<>();
        for (String eventId : strings(values.path(EVENT_SCOPE))) requestedEvents.add(positiveId(eventId));
        requestedEvents.sort(Long::compareTo);
        List<Option> options = eventOptions();
        Set<Long> validEvents = new HashSet<>(current.events());
        options.forEach(option -> validEvents.add(Long.valueOf(option.value())));
        if (!validEvents.containsAll(requestedEvents)) {
            throw new TagtogException(400, "CRM_EVENT_SCOPE_INVALID", "Select existing events from this CRM workspace");
        }

        NativePermissions next = new NativePermissions(new ArrayList<>(requestedRoles), requestedEvents);
        if (current.equals(next)) return record(target, current, options);

        saveNative(target.nativeUserId(), current, next);
        String nextLinkVersion = UUID.randomUUID().toString();
        int updated = db.update("""
                UPDATE public.tagtog_identity_links SET link_version = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ? AND link_version = ?
                """, nextLinkVersion, target.linkId(), target.linkVersion());
        if (updated != 1) {
            throw new TagtogException(409, "CRM_PERMISSIONS_STALE", "CRM permissions changed. Refresh and try again");
        }
        return record(new Target(target.linkId(), target.nativeUserId(), nextLinkVersion), next, options);
    }

    long authorize(String authorization, String company, String actor) {
        if (!config.enabled || !config.roleManagementEnabled) {
            throw new TagtogException(404, "CRM_MANAGEMENT_DISABLED", "CRM permission management is unavailable");
        }
        config.requireEnabled();
        String secret = config.roleManagementSecret;
        if (secret == null || !secret.matches("[A-Za-z0-9_-]{32,128}") || secret.equals(config.clientSecret)) {
            throw unavailable();
        }
        if (authorization == null || authorization.length() > 135 || !authorization.startsWith("Bearer ")
                || !MessageDigest.isEqual(hash(secret), hash(authorization.substring(7)))) {
            throw new TagtogException(401, "CRM_MANAGEMENT_AUTH_REQUIRED", "Management authorization is required");
        }
        if (positiveId(company) != config.companyId) {
            throw new TagtogException(403, "CRM_MANAGEMENT_COMPANY_DENIED", "CRM workspace access is not authorized");
        }
        return positiveId(actor);
    }

    void requireOwnedDataset() {
        String dataset = config.roleManagementDatasetId;
        if (dataset == null || !dataset.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || dataset.equals("00000000-0000-0000-0000-000000000000")) {
            throw unavailable();
        }
        Boolean owned = db.queryForObject("""
                SELECT count(*) = 1 AND count(*) FILTER (
                    WHERE id=1 AND application='CRM' AND company_id=? AND dataset_id=CAST(? AS uuid)
                ) = 1
                FROM tagtog.instance_owner
                """, Boolean.class, config.companyId, dataset);
        if (!Boolean.TRUE.equals(owned)) throw unavailable();
    }

    private Target target(String subject, boolean lock) {
        return db.query(LINK_QUERY + (lock ? " FOR UPDATE" : ""),
                        (row, index) -> new Target(row.getLong(1), row.getLong(2), row.getString(3)),
                        config.issuer, subject).stream().findFirst()
                .orElseThrow(() -> new TagtogException(404, "CRM_IDENTITY_UNMAPPED", "No CRM account is linked to this member"));
    }

    private NativePermissions readNative(long nativeUserId) {
        List<String> roles = db.queryForList(
                "SELECT role FROM public.user_roles WHERE user_id=? ORDER BY role", String.class, nativeUserId);
        List<Long> eventIds = db.queryForList(
                "SELECT event_id FROM public.user_allowed_events WHERE user_id=? ORDER BY event_id", Long.class, nativeUserId);
        if (!VALID_ROLES.containsAll(roles)) throw unavailable();
        return new NativePermissions(roles, eventIds);
    }

    private List<Option> eventOptions() {
        return db.query("SELECT id,name FROM public.events ORDER BY name,id",
                (row, index) -> new Option(Long.toString(row.getLong(1)),
                        row.getString(2) == null || row.getString(2).isBlank() ? "Event #" + row.getLong(1) : row.getString(2)));
    }

    private void saveNative(long nativeUserId, NativePermissions current, NativePermissions next) {
        if (!current.roles().equals(next.roles())) {
            db.update("DELETE FROM public.user_roles WHERE user_id=?", nativeUserId);
            if (!next.roles().isEmpty()) {
                db.batchUpdate("INSERT INTO public.user_roles(user_id,role) VALUES (?,?)",
                        next.roles().stream().map(role -> new Object[]{nativeUserId, role}).toList());
            }
        }
        if (!current.events().equals(next.events())) {
            db.update("DELETE FROM public.user_allowed_events WHERE user_id=?", nativeUserId);
            if (!next.events().isEmpty()) {
                db.batchUpdate("INSERT INTO public.user_allowed_events(user_id,event_id) VALUES (?,?)",
                        next.events().stream().map(event -> new Object[]{nativeUserId, event}).toList());
            }
        }
    }

    private Permissions record(Target target, NativePermissions permissions, List<Option> events) {
        List<Option> visibleEvents = new ArrayList<>(events);
        Set<String> currentCatalog = new HashSet<>(events.stream().map(Option::value).toList());
        for (Long assigned : permissions.events()) {
            String value = Long.toString(assigned);
            if (!currentCatalog.contains(value)) visibleEvents.add(new Option(value, "Event #" + value + " (tidak tersedia)"));
        }
        List<Field> fields = List.of(
                new Field(CAPABILITY, "Role CRM", "multi", ROLE_OPTIONS, "Kosongkan untuk mencabut akses native CRM."),
                new Field(EVENT_SCOPE, "Akses event", "multi", List.copyOf(visibleEvents), "Administrator CRM dapat mengakses seluruh event."));
        return new Permissions(version(target, permissions), fields, Map.of(
                CAPABILITY, List.copyOf(permissions.roles()),
                EVENT_SCOPE, permissions.events().stream().map(String::valueOf).toList()));
    }

    private static String version(Target target, NativePermissions permissions) {
        return HexFormat.of().formatHex(hash("crm-permissions-v1:" + target.linkVersion()
                + ":" + permissions.roles() + ":" + permissions.events()));
    }

    private static Set<String> strings(JsonNode list) {
        if (!list.isArray()) throw invalid();
        Set<String> values = new TreeSet<>();
        for (JsonNode item : list) {
            if (!item.isTextual() || !values.add(item.asText())) throw invalid();
        }
        return values;
    }

    static long positiveId(String value) {
        if (value != null && value.matches("[1-9][0-9]{0,18}")) {
            try { return Long.parseLong(value); }
            catch (NumberFormatException outsideRange) { throw invalid(); }
        }
        throw invalid();
    }

    static byte[] hash(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static TagtogException invalid() {
        return new TagtogException(400, "CRM_PERMISSIONS_INVALID", "Invalid CRM permission values");
    }

    private static TagtogException unavailable() {
        return new TagtogException(503, "CRM_MANAGEMENT_UNAVAILABLE", "CRM permission management is unavailable");
    }
}
