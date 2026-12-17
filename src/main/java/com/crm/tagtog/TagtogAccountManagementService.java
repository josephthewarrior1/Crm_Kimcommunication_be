package com.crm.tagtog;

import com.crm.domain.Role;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TagtogAccountManagementService {
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NATIVE_COLUMNS = "u.id, u.username, u.email, u.full_name";
    private final JdbcTemplate db;
    private final TagtogRoleManagementService guard;
    private final TagtogProperties config;

    public TagtogAccountManagementService(JdbcTemplate db, TagtogRoleManagementService guard, TagtogProperties config) {
        this.db = db;
        this.guard = guard;
        this.config = config;
    }

    public record Option(String value, String label) {}
    public record Field(String key, String label, String type, List<Option> options, Integer maxLength, String hint) {}
    public record Account(boolean linked, String version, List<Field> fields, Map<String, Object> values) {}
    private record Native(long id, String username, String email, String name) {}
    private record Link(Native user, boolean suspended, String revision) {}
    private record Identity(String email, String name) {}
    private record OnboardLink(long nativeId, boolean suspended, String revision) {}
    private record Snapshot(Account document, Link link, List<Native> available) {}

    public record RoleOption(String code, String label) {}
    public record StaffRole(String subject, String state, String role, String version, List<RoleOption> options) {}
    private static final List<RoleOption> STAFF_ROLES = List.of(
            new RoleOption(Role.USER.name(), "User klien"),
            new RoleOption(Role.MANAGER.name(), "PIC kantor"),
            new RoleOption(Role.ADMIN.name(), "Admin CRM"));
    private static final List<RoleOption> OFFICE_STAFF_ROLES = STAFF_ROLES.stream()
            .filter(option -> supportsOfficeStaffRole(option.code())).toList();

    boolean canAssignOfficeAdmin() {
        return config.officeAppAdmins && config.enabled && config.companyId != null && config.companyId > 0;
    }

    static boolean supportsStaffRole(String code) {
        return STAFF_ROLES.stream().anyMatch(option -> option.code().equals(code));
    }

    static boolean supportsOfficeStaffRole(String code) {
        return Role.USER.name().equals(code) || Role.MANAGER.name().equals(code);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Account read(String auth, String company, String actor, String subject, String encodedEmail) {
        authorize(auth, company, actor, subject);
        return snapshot(subject, targetEmail(encodedEmail), false).document();
    }

    @Transactional
    public Account save(String auth, String company, String actor, String subject, String encodedEmail, JsonNode body) {
        long actorId = authorize(auth, company, actor, subject);
        if (body == null || !body.isObject() || body.size() != 3 || !body.path("values").isObject()
                || !body.path("version").isTextual() || !body.path("identity").isObject() || body.path("identity").size() != 2) throw invalid();
        JsonNode values = body.get("values");
        JsonNode identity = body.get("identity");
        var email = text(identity, "email").toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(email).matches() || !email.equals(targetEmail(encodedEmail))) throw invalid();
        var central = new Identity(email, text(identity, "fullName"));
        // Same-instance lifecycle operations are rare and can race across multiple subjects claiming a single native identity.
        db.query("SELECT pg_advisory_xact_lock(185109003, 1)", rs -> { });
        Snapshot previous = snapshot(subject, email, true);
        if (!previous.document().version().equals(body.path("version").textValue())) throw stale();
        if (values.size() != previous.document().values().size()
                || !previous.document().values().keySet().stream().allMatch(values::has)) throw invalid();

        String action = text(values, "accountAction");
        long nativeId;
        if (previous.link() == null) {
            nativeId = provision(subject, values, action, central, previous.available());
            if (nativeId == 0) return previous.document();
        } else {
            Link link = previous.link();
            nativeId = link.user().id();
            if (!values.path("enabled").isBoolean()) throw invalid();
            String username = text(values, "username");
            boolean enabled = values.get("enabled").booleanValue();
            if (action.equals("unlink")) {
                if (enabled == link.suspended() || !username.equals(link.user().username())) throw invalid();
                db.update("DELETE FROM public.tagtog_identity_links WHERE issuer=? AND subject=?", config.issuer, subject);
            } else {
                if (!action.equals("keep") && !action.equals("sync")) throw invalid();
                boolean sync = action.equals("sync");
                Native old = link.user();
                String nextEmail = sync ? central.email() : old.email();
                String nextName = sync ? central.name() : old.name();
                boolean profileChanged = !old.username().equals(username) || !Objects.equals(old.email(), nextEmail) || !Objects.equals(old.name(), nextName);
                if (!profileChanged && enabled != link.suspended()) return previous.document();
                if (profileChanged) {
                    db.update("UPDATE public.app_users SET username=?, email=?, full_name=? WHERE id=?", username, nextEmail, nextName, nativeId);
                }
                db.update("UPDATE public.tagtog_identity_links SET management_suspended=?, link_version=?, updated_at=CURRENT_TIMESTAMP WHERE issuer=? AND subject=?",
                        !enabled, UUID.randomUUID().toString(), config.issuer, subject);
            }
        }
        db.update("INSERT INTO public.tagtog_crm_account_changes(issuer,subject,native_id,actor_subject,action) VALUES (?,?,?,?,?)",
                config.issuer, subject, nativeId, actorId, action);
        return snapshot(subject, email, false).document();
    }

    private long authorize(String auth, String company, String actor, String subject) {
        long actorId = guard.authorize(auth, company, actor);
        if (actorId == TagtogRoleManagementService.positiveId(subject)) {
            throw new TagtogException(403, "CRM_SELF_MANAGEMENT_DENIED", "Select a member of the CRM company");
        }
        guard.requireOwnedDataset();
        return actorId;
    }

    /** Native roles remain owned by CRM. The caller has already resolved the target and administrator with IAM. */
    @Transactional
    public Map<String, Object> onboard(String subject, TagtogIamClient.StaffIdentity staff, Long requestedNativeId, Role initialRole) {
        db.query("SELECT pg_advisory_xact_lock(185109003, 1)", rs -> {});
        // Serialize with native profile edits as well as central imports while validating a normalized email.
        db.query("SELECT public.crm_tagtog_lock_native_users()", rs -> {});
        OnboardLink link = onboardLink(subject, true);
        if (link != null) {
            if (requestedNativeId != null && requestedNativeId != link.nativeId()) throw staffLinkConflict();
            return onboardResult(subject, link.nativeId(), link.suspended());
        }
        var matches = db.queryForList("SELECT id FROM public.app_users WHERE lower(btrim(email))=? ORDER BY id",
                Long.class, staff.email());
        long id;
        if (matches.isEmpty()) {
            if (requestedNativeId != null) throw staffLinkConflict();
            id = createStaffUser(subject, new Identity(staff.email(), staff.name()), initialRole);
        } else {
            if (matches.size() != 1) throw staffLinkConflict();
            id = matches.get(0);
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT FROM public.tagtog_identity_links WHERE crm_user_id=?)",
                    Boolean.class, id))) throw staffLinkConflict();
            if (requestedNativeId == null) return Map.of("subject", subject, "state", "review", "candidateId", id);
            if (requestedNativeId != id) throw staffLinkConflict();
        }
        linkNative(subject, id);
        db.update("INSERT INTO public.tagtog_crm_account_changes(issuer,subject,native_id,actor_subject,action) VALUES (?,?,?,?,?)",
                config.issuer, subject, id, staff.actorId(), matches.isEmpty() ? "create" : "link");
        return onboardResult(subject, id, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public StaffRole staffRole(String subject) {
        return readStaffRole(subject, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public StaffRole officeStaffRole(String subject) {
        return readStaffRole(subject, true);
    }

    private StaffRole readStaffRole(String subject, boolean office) {
        OnboardLink link = onboardLink(subject, false);
        return roleDocument(subject, link, link == null ? List.of() : nativeRoles(link.nativeId()), office);
    }

    private StaffRole roleDocument(String subject, OnboardLink link, List<String> roles, boolean office) {
        // Match the effective role shown by the native CRM user list for imported multi-role profiles.
        String effective = List.of(Role.ADMIN, Role.MANAGER, Role.USER).stream().map(Role::name)
                .filter(roles::contains).findFirst().orElse(null);
        String state;
        if (link == null) state = "missing";
        else if (link.revision() == null || link.revision().isBlank()
                || !roles.stream().allMatch(TagtogAccountManagementService::supportsStaffRole)) {
            state = "conflict";
            effective = null;
        } else if (link.suspended() || roles.isEmpty()) state = "inactive";
        else state = "ready";
        String version = snapshotVersion("crm-staff-role-v1", config.issuer, config.companyId, subject, link, roles);
        if (office && !canAssignOfficeAdmin() && roles.contains(Role.ADMIN.name())) {
            return new StaffRole(subject, "conflict", Role.ADMIN.name(), version, List.of());
        }
        return new StaffRole(subject, state, effective, version, office && !canAssignOfficeAdmin() ? OFFICE_STAFF_ROLES : STAFF_ROLES);
    }

    @Transactional
    public StaffRole updateStaffRole(String subject, long actor, Role role, String version) {
        return changeStaffRole(subject, actor, role, version, false);
    }

    @Transactional
    public StaffRole updateOfficeStaffRole(String subject, long actor, Role role, String version) {
        return changeStaffRole(subject, actor, role, version, true);
    }

    private StaffRole changeStaffRole(String subject, long actor, Role role, String version, boolean office) {
        if (actor <= 0 || actor == TagtogRoleManagementService.positiveId(subject)) {
            throw new TagtogException(403, "CRM_SELF_MANAGEMENT_DENIED", "Select a company staff member");
        }
        // Serialize competing demotions and link lifecycle changes before locking the target.
        db.query("SELECT pg_advisory_xact_lock(185109003, 1)", rs -> {});
        OnboardLink link = onboardLink(subject, true);
        if (link == null) throw staffLinkConflict();
        long id = link.nativeId();
        List<String> roles = nativeRoles(id, true);
        // Check the locked native role set, even when another administrator promoted the target since GET.
        if (!supportsStaffRole(role.name()) || office && !canAssignOfficeAdmin() && (!supportsOfficeStaffRole(role.name()) || roles.contains(Role.ADMIN.name()))) {
            throw new TagtogException(403, "CRM_OFFICE_ROLE_PROTECTED", "Only a TAGTOG super administrator can change CRM administrator access");
        }
        StaffRole current = roleDocument(subject, link, roles, office);
        if (!current.version().equals(version)) throw stale();
        if (!"ready".equals(current.state())) throw staffLinkConflict();
        if (role.name().equals(current.role())) return current;
        if (roles.contains(Role.ADMIN.name())) {
            var others = db.queryForList("""
                    SELECT l.crm_user_id FROM public.tagtog_identity_links l
                    JOIN public.user_roles r ON r.user_id = l.crm_user_id
                    WHERE l.issuer=? AND l.crm_user_id<>? AND l.management_suspended=false
                      AND l.link_version IS NOT NULL AND l.link_version<>'' AND r.role='ADMIN'
                    ORDER BY l.crm_user_id LIMIT 1 FOR UPDATE
                    """, Long.class, config.issuer, id);
            if (others.isEmpty()) {
                throw new TagtogException(409, "CRM_LAST_ADMIN", "Assign another active CRM administrator first");
            }
        }
        // Rotate the revision for stale forms. Only sessions for the unchanged binding
        // can follow a role-only edit. Each request loads current roles and rechecks IAM.
        String revision = UUID.randomUUID().toString();
        if (db.update("""
                UPDATE public.tagtog_identity_links SET link_version=?, updated_at=CURRENT_TIMESTAMP
                WHERE issuer=? AND subject=? AND crm_user_id=? AND link_version=? AND management_suspended=false
                """, revision, config.issuer, subject, id, link.revision()) != 1) throw stale();
        if (canAssignOfficeAdmin()) {
            db.update("""
                    UPDATE public.session_tokens SET tagtog_mapping_version=?
                    WHERE tagtog_issuer=? AND tagtog_subject=? AND user_id=? AND tagtog_company_id=?
                      AND tagtog_mapping_version=? AND NOT tagtog_revoked AND tagtog_session_id IS NOT NULL
                      AND tagtog_expires_at>CURRENT_TIMESTAMP AND expires_at>(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                    """, revision, config.issuer, subject, id, config.companyId, link.revision());
        }
        if (db.update("DELETE FROM public.user_roles WHERE user_id=?", id) != roles.size()) throw stale();
        db.update("INSERT INTO public.user_roles(user_id,role) VALUES (?,?)", id, role.name());
        db.update("INSERT INTO public.tagtog_crm_account_changes(issuer,subject,native_id,actor_subject,action) VALUES (?,?,?,?,?)",
                config.issuer, subject, id, actor, "role");
        return roleDocument(subject, new OnboardLink(id, false, revision), List.of(role.name()), office);
    }

    public record ProfileReadiness(String subject, long companyId, boolean linked, boolean ready, boolean canManageSettings) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfileReadiness profileReadiness(String subject) {
        OnboardLink link = onboardLink(subject, false);
        if (link == null) return new ProfileReadiness(subject, config.companyId, false, false, false);
        List<String> roles = nativeRoles(link.nativeId());
        boolean ready = !link.suspended() && link.revision() != null && !roles.isEmpty();
        return new ProfileReadiness(subject, config.companyId, true, ready, ready && roles.contains(Role.ADMIN.name()));
    }

    private OnboardLink onboardLink(String subject, boolean lock) {
        var links = db.query("""
                SELECT crm_user_id, management_suspended, link_version
                FROM public.tagtog_identity_links WHERE issuer=? AND subject=?
                """ + (lock ? " FOR UPDATE" : ""),
                (rs, index) -> new OnboardLink(rs.getLong(1), rs.getBoolean(2), rs.getString(3)), config.issuer, subject);
        return links.isEmpty() ? null : links.get(0);
    }

    private List<String> nativeRoles(long id) {
        return nativeRoles(id, false);
    }

    private List<String> nativeRoles(long id, boolean lock) {
        // The identity link is already locked for edits. Only lock role rows
        // so the application needs no UPDATE privilege on the user profile.
        return db.queryForList("""
                SELECT r.role FROM public.user_roles r
                JOIN public.app_users u ON u.id=r.user_id
                WHERE u.id=? ORDER BY r.role
                """ + (lock ? " FOR UPDATE OF r" : ""), String.class, id);
    }

    private Map<String, Object> onboardResult(String subject, long id, boolean suspended) {
        List<String> roles = nativeRoles(id);
        return Map.of("subject", subject, "crmUserId", id, "active", !suspended && !roles.isEmpty(), "roles", roles);
    }

    private static TagtogException staffLinkConflict() {
        return new TagtogException(409, "CRM_LINK_CONFLICT", "Review the existing native CRM account before linking");
    }

    private long provision(String subject, JsonNode values, String action, Identity identity, List<Native> available) {
        if (!values.path("confirmLink").isBoolean()) throw invalid();
        boolean confirmed = values.get("confirmLink").booleanValue();
        String selected = text(values, "nativeUserId");
        long nativeId;
        if (action.equals("pending") && selected.equals("none") && !confirmed) return 0;
        if (action.equals("create") && selected.equals("none") && !confirmed) {
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT FROM public.app_users WHERE lower(btrim(email))=?)",
                    Boolean.class, identity.email()))) throw collision();
            nativeId = createStaffUser(subject, identity, Role.USER);
        } else if (action.equals("link") && confirmed) {
            long selectedId = TagtogRoleManagementService.positiveId(selected);
            Native nativeUser = available.stream().filter(row -> row.id() == selectedId).findFirst().orElseThrow(TagtogAccountManagementService::collision);
            String nativeEmail = nativeUser.email() == null ? "" : nativeUser.email().strip().toLowerCase(Locale.ROOT);
            if (EMAIL.matcher(nativeEmail).matches() && !nativeEmail.equals(identity.email())) throw collision();
            if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT FROM public.app_users WHERE id<>? AND lower(btrim(email))=?)",
                    Boolean.class, selectedId, identity.email()))) throw collision();
            nativeId = selectedId;
        } else throw invalid();
        linkNative(subject, nativeId);
        return nativeId;
    }

    private long createStaffUser(String subject, Identity identity, Role role) {
        // The native login column is required for legacy data. This marker cannot match a bcrypt password.
        long nativeId = db.queryForObject("INSERT INTO public.app_users(username,email,full_name,password,created_at) VALUES (?,?,?,'!tagtog-sso!',CURRENT_TIMESTAMP) RETURNING id",
                Long.class, "tagtog-" + subject, identity.email(), identity.name());
        db.update("INSERT INTO public.user_roles(user_id,role) VALUES (?,?)", nativeId, role.name());
        return nativeId;
    }

    private void linkNative(String subject, long nativeId) {
        db.update("INSERT INTO public.tagtog_identity_links (issuer,subject,crm_user_id,link_version,updated_at) VALUES (?,?,?,?,CURRENT_TIMESTAMP)",
                config.issuer, subject, nativeId, UUID.randomUUID().toString());
    }

    private Snapshot snapshot(String subject, String email, boolean lock) {
        String linkedSql = "SELECT " + NATIVE_COLUMNS + ",l.management_suspended,l.link_version FROM public.tagtog_identity_links l "
                + "JOIN public.app_users u ON u.id=l.crm_user_id WHERE l.issuer=? AND l.subject=?" + (lock ? " FOR UPDATE OF l,u" : "");
        List<Link> links = db.query(linkedSql, (rs, n) -> new Link(new Native(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4)),
                rs.getBoolean(5),rs.getString(6)), config.issuer, subject);
        Link link = links.isEmpty() ? null : links.get(0);
        List<Native> available = link != null ? List.of() : db.query("SELECT " + NATIVE_COLUMNS + " FROM public.app_users u WHERE NOT EXISTS "
                + "(SELECT FROM public.tagtog_identity_links l WHERE l.crm_user_id=u.id) AND (lower(btrim(u.email))=? OR nullif(btrim(u.email),'') IS NULL "
                + "OR (position('@' IN u.username)=0 AND lower(btrim(u.email))=lower(btrim(u.username)))) ORDER BY u.id",
                (rs, n) -> new Native(rs.getLong(1),rs.getString(2),rs.getString(3),rs.getString(4)), email);
        Long history = db.queryForObject("SELECT COALESCE(max(id),0) FROM public.tagtog_crm_account_changes WHERE issuer=? AND subject=?",
                Long.class, config.issuer, subject);
        String version = snapshotVersion(config.roleManagementDatasetId, config.issuer, subject, email, history, link, available);
        if (link == null) {
            List<Option> candidates = new ArrayList<>();
            candidates.add(new Option("none", "Pilih akun CRM"));
            for (Native user : available) {
                String identifier = user.email() == null || user.email().isBlank() ? user.username() : user.email();
                candidates.add(new Option(Long.toString(user.id()), user.username() + " · " + identifier + " · #" + user.id()));
            }
            List<Field> fields = List.of(select("accountAction", "Tindakan", List.of(
                    new Option("pending", "Pilih tindakan"), new Option("create", "Buat akun CRM staf"), new Option("link", "Tautkan akun CRM yang ada"))),
                    select("nativeUserId", "Akun CRM lama", candidates),
                    new Field("confirmLink","Saya sudah memeriksa pemilik akun CRM yang dipilih","toggle",null,null,null));
            return new Snapshot(new Account(false,version,fields,Map.of("accountAction","pending","nativeUserId","none","confirmLink",false)),null,available);
        }
        List<Field> fields = List.of(
                select("accountAction","Tindakan",List.of(new Option("keep","Kelola akun"), new Option("sync","Samakan nama dan email dengan TAGTOG"),
                        new Option("unlink","Lepas tautan dari akun CRM"))),
                new Field("username","Username CRM","text",null,255,null),
                new Field("enabled","Akses akun CRM aktif","toggle",null,null,"Menonaktifkan akses mempertahankan peran, kontak, dan event."));
        return new Snapshot(new Account(true,version,fields,Map.of("accountAction","keep","username",link.user().username(),"enabled",!link.suspended())),link,available);
    }

    private static String snapshotVersion(Object... fields) {
        try {
            return HexFormat.of().formatHex(TagtogRoleManagementService.hash(JSON.writeValueAsString(fields)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid CRM account snapshot", e);
        }
    }

    private static Field select(String key, String label, List<Option> options) {
        return new Field(key, label, "select", options, null, null);
    }

    private static String targetEmail(String encoded) {
        if (encoded == null || !encoded.matches("[A-Za-z0-9_-]{3,1024}")) throw invalid();
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(encoded);
            String value = new String(bytes, StandardCharsets.UTF_8).strip().toLowerCase(Locale.ROOT);
            if (value.length() > 255 || value.indexOf('\uFFFD') >= 0 || !EMAIL.matcher(value).matches()
                    || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
            return value;
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
    }

    private static String text(JsonNode node, String key) {
        JsonNode entry = node.path(key);
        if (!entry.isTextual()) throw invalid();
        String value = entry.textValue().strip();
        if (value.isEmpty() || value.length() > 255 || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return value;
    }

    static TagtogException collision() {
        return new TagtogException(422, "CRM_ACCOUNT_CONFLICT", "Choose an unoccupied matching CRM account or another username");
    }
    private static TagtogException invalid() {
        return new TagtogException(422, "CRM_ACCOUNT_INPUT_INVALID", "Check the CRM account action, selected account, and confirmation");
    }
    private static TagtogException stale() {
        return new TagtogException(409, "CRM_ACCOUNT_STALE", "CRM accounts changed. Reload before saving");
    }
}
