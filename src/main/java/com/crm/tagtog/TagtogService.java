package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.domain.SessionToken;
import com.crm.repository.SessionTokenRepository;
import com.crm.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class TagtogService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern EVENT_DIRECTORY_PICKER = Pattern.compile("/api/events/[^/]+/available-databases/?");
    private final TagtogProperties config;
    private final TagtogIamClient iam;
    private final TagtogIdentityRepository identities;
    private final SessionTokenRepository sessions;
    private final UserRepository users;
    private final com.crm.service.AuditLogService audit;

    public TagtogService(TagtogProperties config, TagtogIamClient iam, TagtogIdentityRepository identities,
                         SessionTokenRepository sessions, UserRepository users, com.crm.service.AuditLogService audit) {
        this.audit = audit;
        this.config = config; this.iam = iam; this.identities = identities;
        this.sessions = sessions; this.users = users;
    }

    @Transactional
    public Map<String, Object> exchange(String code, String verifier, String redirectUri) {
        config.requireEnabled();
        if (!Objects.equals(config.redirectUri, redirectUri) || code == null || !code.matches("[A-Za-z0-9_-]{43}")
                || verifier == null || !verifier.matches("[A-Za-z0-9._~-]{43,128}"))
            throw new TagtogException(400, "SSO_REQUEST_INVALID", "Invalid central login exchange");
        Instant started = Instant.now();
        JsonNode issued = iam.exchange(code, verifier, redirectUri);
        String subject = issued.path("user").path("id").asText();
        requireSubject(subject);
        String centralSession = issued.path("ssoSessionId").asText();
        long ttl = issued.path("sessionExpiresIn").asLong(issued.path("expiresIn").asLong(0));
        if (!centralSession.matches("[A-Za-z0-9_-]{43}") || ttl <= 0)
            throw loginRequired();
        JsonNode access = iam.check(subject, centralSession);
        requirePermission(access, subject, "GET", "/api/auth/me");
        TagtogCompanyScope.requireAccess(config, issued);
        TagtogCompanyScope.requireAccess(config, access);
        var link = identities.findByIssuerAndSubject(config.issuer, subject).orElseThrow(() ->
                new TagtogException(409, "CRM_IDENTITY_UNMAPPED", "Ask a TAGTOG administrator to link your existing CRM account"));
        if (link.isManagementSuspended()) throw unavailableUser();
        AppUser user = users.findById(link.getCrmUserId()).orElseThrow(TagtogService::unavailableUser);
        requireLocalUser(user);
        requireDedicatedServiceUser(user, TagtogServiceScope.parse(access, config.companyId));
        if (link.getLinkVersion() == null) throw loginRequired();
        Instant expires = started.plusSeconds(Math.min(ttl, java.time.Duration.ofDays(180).toSeconds()));
        if (!expires.isAfter(Instant.now())) throw loginRequired();
        byte[] random = new byte[32]; RANDOM.nextBytes(random);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        sessions.save(SessionToken.builder().user(user).tokenHash(digest(token))
                .expiresAt(LocalDateTime.ofInstant(expires, ZoneOffset.UTC)).tagtogIssuer(config.issuer)
                .tagtogSubject(subject).tagtogSessionId(centralSession).tagtogExpiresAt(expires)
                .tagtogMappingVersion(link.getLinkVersion())
                .tagtogCompanyId(config.companyId)
                .tagtogRevoked(false).build());
        audit.recordUserAction(user, "AUTH", "LOGIN", null, "Session Login",
                "Pengguna '" + user.getUsername() + "' berhasil login melalui TAGTOG.");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("token", token); result.put("expiresAt", expires);
        result.put("userId", user.getId()); result.put("username", user.getUsername());
        result.put("email", user.getEmail()); result.put("fullName", user.getFullName());
        result.put("roles", user.getRoles()); result.put("allowedEventIds", user.getAllowedEventIds());
        result.put("companyId", config.companyId);
        return result;
    }

    public record NativeIdentity(AppUser user, TagtogServiceScope scope, JsonNode access, String subject) {}
    /** Live identity validation is also used internally by human-controlled enrollment. */
    @Transactional(readOnly = true)
    public NativeIdentity identity(String token) {
        config.requireEnabled();
        if (!opaque(token)) throw loginRequired();
        SessionToken session = sessions.findByTokenHash(digest(token)).orElseThrow(TagtogService::loginRequired);
        Instant now = Instant.now();
        if (session.isTagtogRevoked() || !Objects.equals(config.issuer, session.getTagtogIssuer())
                || session.getTagtogExpiresAt() == null || !session.getTagtogExpiresAt().isAfter(now)
                || session.getExpiresAt() == null || !session.getExpiresAt().isAfter(LocalDateTime.ofInstant(now, ZoneOffset.UTC))
                || session.getTagtogSubject() == null || session.getTagtogSessionId() == null || session.getTagtogMappingVersion() == null
                || !Objects.equals(config.companyId, session.getTagtogCompanyId())) throw loginRequired();
        requireLocalUser(session.getUser());
        var link = identities.findByIssuerAndSubject(config.issuer, session.getTagtogSubject()).orElseThrow(TagtogService::loginRequired);
        if (link.isManagementSuspended() || !Objects.equals(link.getCrmUserId(), session.getUser().getId()) || !Objects.equals(link.getLinkVersion(), session.getTagtogMappingVersion())) throw loginRequired();
        JsonNode access = iam.check(session.getTagtogSubject(), session.getTagtogSessionId());
        requirePermission(access, session.getTagtogSubject(), "GET", "/api/auth/me");
        TagtogCompanyScope.requireAccess(config, access);
        var scope=TagtogServiceScope.parse(access,config.companyId);requireDedicatedServiceUser(session.getUser(),scope);
        return new NativeIdentity(session.getUser(),scope,access,session.getTagtogSubject());
    }
    @Transactional(readOnly = true)
    public AppUser authorize(String token, String method, String path) {
        return authorizedIdentity(token, method, path).user();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> currentUser(String token) {
        var identity = authorizedIdentity(token, "GET", "/api/auth/me");
        var profile = userView(identity.user());
        profile.put("pmsIncluded", hasPmsPackage(identity.access()));
        return profile;
    }

    private NativeIdentity authorizedIdentity(String token, String method, String path) {
        var identity=identity(token);
        requirePermission(identity.access(),identity.subject(),method,path);
        if (identity.scope() != null) {
            identity.scope().requireCrmRoute(method, path);
        } else {
            requireNativeDirectoryRole(identity.user(), path);
        }
        if (path.startsWith("/api/integrations/tagtog/project-import/") && !hasPmsPackage(identity.access()))
            throw new TagtogException(403, "PMS_PACKAGE_REQUIRED", "Sinkronisasi memerlukan paket dengan PMS aktif.");
        return identity;
    }

    private static boolean hasPmsPackage(JsonNode access) {
        var apps = access.path("officeApplications");
        if (!apps.isArray() || !"HUMAN".equals(access.path("actorType").textValue())) return false;
        boolean crm = false, pms = false;
        for (var app : apps) {
            crm |= "CRM".equals(app.textValue());
            pms |= "PMS".equals(app.textValue());
        }
        return crm && pms;
    }

    private static void requireNativeDirectoryRole(AppUser user, String path) {
        boolean directory = path.equals("/api/companies") || path.startsWith("/api/companies/")
                || path.equals("/api/databases") || path.startsWith("/api/databases/")
                || EVENT_DIRECTORY_PICKER.matcher(path).matches();
        if (!directory) return;
        var roles = user.getRoles();
        if (roles == null || (!roles.contains(Role.ADMIN) && !roles.contains(Role.MANAGER))) {
            throw new TagtogException(403, "CRM_DIRECTORY_ACCESS_REQUIRED", "CRM directory access requires an administrator or PIC");
        }
    }

    private static void requireDedicatedServiceUser(AppUser user,TagtogServiceScope scope){if(scope!=null&&!Set.of(com.crm.domain.Role.MANAGER).equals(user.getRoles()))throw TagtogServiceScope.denied();}

    static void requirePermission(JsonNode check, String subject, String method, String path) {
        if (!check.path("active").asBoolean(false) || !subject.equals(check.path("user").path("id").asText())) throw loginRequired();
        if (!check.path("hasSystemAccess").asBoolean(false)) throw denied();
        // TAGTOG owns live application entitlement, including the company
        // package. Native CRM roles own human actions. The legacy flag root read
        // can mutate contacts and retains its stricter gate.
        boolean mutatingFlagRead = Set.of("GET", "HEAD").contains(method)
                && (path.equals("/api/flagged-identities") || path.equals("/api/flagged-identities/"));
        if ("HUMAN".equals(check.path("actorType").asText()) && !mutatingFlagRead
                && Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").contains(method)) return;
        boolean view = false, create = false, edit = false, delete = false;
        for (JsonNode permission : check.path("permissions")) {
            if (!"CRM".equals(permission.path("systemCode").asText()) || !"workspace".equals(permission.path("featureCode").asText())) continue;
            view |= permission.path("canView").asBoolean(false); create |= permission.path("canCreate").asBoolean(false);
            edit |= permission.path("canEdit").asBoolean(false); delete |= permission.path("canDelete").asBoolean(false);
        }
        boolean allowed = switch (method) {
            case "GET", "HEAD" -> {
                // Legacy flag reads can link identities and deactivate contacts.
                if (mutatingFlagRead) yield edit && delete;
                yield view;
            }
            case "DELETE" -> {
                // Removing a flag can reactivate contacts and update participant statuses.
                if (path.matches("/api/flagged-identities/[1-9][0-9]*")) yield edit && delete;
                yield delete;
            }
            case "PUT", "PATCH" -> {
                // These update bodies/statuses can soft-delete or restore existing contacts.
                if (path.matches("/api/databases/[1-9][0-9]*")
                        || path.matches("/api/flagged-identities/[1-9][0-9]*")
                        || path.matches("/api/removal-requests/[1-9][0-9]*/status")) yield edit && delete;
                yield edit;
            }
            case "POST" -> {
                if (path.matches("/api/integrations/tagtog/projects/[1-9][0-9]*/background-access")) yield edit;
                if (path.equals("/api/integrations/tagtog/projects/preview")) yield create && edit;
                if (path.equals("/api/integrations/tagtog/projects/apply")) yield create && edit;
                if (path.equals("/api/databases/import/preview") || path.equals("/api/databases/merge/preview")
                        || path.matches("/api/events/[1-9][0-9]*/participants/import/validate")) yield view;
                // Merge/cleaner operations delete source records; the HTTP verb alone is insufficient.
                if (path.equals("/api/data-cleaner/apply") || path.equals("/api/data-cleaner/merge-groups")
                        || path.equals("/api/databases/merge")) yield edit && delete;
                if (path.equals("/api/removal-requests") || path.equals("/api/flagged-identities")) yield create && edit && delete;
                if (path.equals("/api/databases/import") || path.matches("/api/events/[1-9][0-9]*/participants/import")
                        || path.matches("/api/events/[1-9][0-9]*/sync-ems")) yield create && edit;
                if (path.matches("/api/events/[1-9][0-9]*/assignments/auto-split")) yield edit;
                if (path.equals("/api/companies") || path.matches("/api/companies/[1-9][0-9]*/branches")
                        || path.equals("/api/databases") || path.matches("/api/databases/[1-9][0-9]*/emails")
                        || path.equals("/api/events") || path.equals("/api/event-participants")
                        || path.matches("/api/event-participants/[1-9][0-9]*/activities") || path.equals("/api/groups")
                        || path.equals("/api/audit-logs") || path.equals("/api/personal-email-domains")) yield create;
                // New/unknown POST handlers must be audited before granting a narrower action set.
                yield create && edit && delete;
            }
            default -> false;
        };
        if (!view || !allowed) throw denied();
    }

    /** Local-only sign-out remains available even when IAM is unavailable or revoked. */
    @Transactional
    public void logout(String token) {
        config.requireEnabled();
        if (!opaque(token)) throw loginRequired();
        sessions.findByTokenHash(digest(token)).ifPresent(sessions::delete);
    }

    public void requireAdmin(String auth) { iam.requireSuperAdmin(auth); }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> users() {
        return users.findAll().stream().sorted(Comparator.comparing(AppUser::getId)).map(TagtogService::userView).toList();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> links() {
        return identities.findAll().stream().filter(link -> Objects.equals(config.issuer, link.getIssuer()))
                .sorted(Comparator.comparing(TagtogIdentityLink::getSubject))
                .map(link -> Map.<String, Object>of("issuer", link.getIssuer(), "subject", link.getSubject(),
                        "crmUserId", link.getCrmUserId(), "updatedAt", link.getUpdatedAt())).toList();
    }

    @Transactional
    public void link(String subject, Long userId, String authorization) {
        requireSubject(subject);
        if (userId == null || userId <= 0) throw new TagtogException(400, "CRM_USER_REQUIRED", "Select an existing CRM user");
        iam.requireActiveIdentity(authorization, subject);
        requireLocalUser(users.findById(userId).orElseThrow(() -> new TagtogException(404, "CRM_USER_MISSING", "CRM user not found")));
        identities.findByCrmUserId(userId).ifPresent(existing -> {
            if (!Objects.equals(existing.getIssuer(), config.issuer) || !existing.getSubject().equals(subject))
                throw new TagtogException(409, "CRM_USER_LINKED", "CRM user is already linked to another identity");
        });
        revokeSubject(subject);
        var link = identities.findByIssuerAndSubject(config.issuer, subject).orElseGet(TagtogIdentityLink::new);
        link.setIssuer(config.issuer); link.setSubject(subject); link.setCrmUserId(userId); link.setUpdatedAt(Instant.now());
        link.setLinkVersion(UUID.randomUUID().toString());
        identities.saveAndFlush(link);
    }

    @Transactional
    public void unlink(String subject) {
        requireSubject(subject); revokeSubject(subject);
        identities.findByIssuerAndSubject(config.issuer, subject).ifPresent(identities::delete);
    }

    private void revokeSubject(String subject) {
        var bound = sessions.findByTagtogIssuerAndTagtogSubject(config.issuer, subject);
        bound.forEach(session -> session.setTagtogRevoked(true)); sessions.saveAll(bound);
    }

    public static String bearer(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ") && authorization.length() == 50
                ? authorization.substring(7) : null;
    }
    private static boolean opaque(String token) { return token != null && token.matches("[A-Za-z0-9_-]{43}"); }
    public static String digest(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is unavailable"); }
    }
    private static void requireSubject(String subject) {
        if (subject == null || !subject.matches("[1-9][0-9]{0,18}"))
            throw new TagtogException(400, "IAM_SUBJECT_INVALID", "Invalid central user identity");
    }
    private static void requireLocalUser(AppUser user) {
        if (user == null || user.getId() == null || user.getRoles() == null || user.getRoles().isEmpty()) throw unavailableUser();
    }
    public static Map<String, Object> userView(AppUser user) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", user.getId()); result.put("username", user.getUsername()); result.put("email", user.getEmail());
        result.put("fullName", user.getFullName()); result.put("roles", user.getRoles()); result.put("allowedEventIds", user.getAllowedEventIds());
        return result;
    }
    private static TagtogException unavailableUser() { return new TagtogException(403, "CRM_USER_UNAVAILABLE", "An existing CRM account with assigned roles is required"); }
    private static TagtogException loginRequired() { return new TagtogException(401, "TAGTOG_LOGIN_REQUIRED", "Sign in through TAGTOG to access CRM"); }
    private static TagtogException denied() { return new TagtogException(403, "CRM_ACCESS_DENIED", "Current TAGTOG permissions do not allow this CRM action"); }
}
