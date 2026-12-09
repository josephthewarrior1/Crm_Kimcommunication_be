package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/** Server-to-server IAM calls; no IAM token is persisted in CRM. */
@Component
public class TagtogIamClient {
    private final TagtogProperties config;
    private final RestClient http;
    public TagtogIamClient(TagtogProperties config) {
        this.config = config;
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public JsonNode exchange(String code, String verifier, String redirectUri) {
        return post("/api/sso/token", Map.of("clientId", config.clientId, "clientSecret", config.clientSecret,
                "code", code, "codeVerifier", verifier, "redirectUri", redirectUri));
    }

    public JsonNode check(String subject, String sessionId) {
        return post("/api/sso/check", Map.of("clientId", config.clientId, "clientSecret", config.clientSecret,
                "subject", subject, "ssoSessionId", sessionId));
    }

    public String profileSubject(String authorization) {
        config.requireEnabled();
        if (authorization == null || !authorization.startsWith("Bearer ")
                || authorization.length() <= 7 || authorization.length() > 8192) {
            throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Sign in with TAGTOG");
        }
        try {
            JsonNode user = profileGet("/api/me", authorization);
            JsonNode subject = user.path("id");
            if (!subject.isIntegralNumber() || !subject.canConvertToLong() || subject.longValue() <= 0
                    || !"ACTIVE".equals(user.path("status").asText())) {
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "An active TAGTOG session is required");
            }
            // Older IAM self profiles omit actorType. The application directory below
            // excludes service identities and must confirm this exact CRM enrollment.
            JsonNode actorType = user.get("actorType");
            if ((actorType != null && !"HUMAN".equals(actorType.textValue())) || user.path("platformAdmin").asBoolean(false)
                    || user.path("passwordChangeRequired").asBoolean(false)) throw profileDenied();
            TagtogCompanyScope.requireIdentity(config, user);
            JsonNode applications = profileGet("/api/me/applications", authorization);
            if (!applications.isArray()) throw unavailable();
            int matches = 0;
            for (JsonNode application : applications) {
                JsonNode companyId = application.path("companyId");
                if ("crm".equals(application.path("id").textValue())
                        && config.clientId.equals(application.path("clientId").textValue())
                        && config.redirectUri.equals(application.path("redirectUri").textValue())
                        && companyId.isIntegralNumber() && companyId.canConvertToLong()
                        && config.companyId.equals(companyId.longValue())) matches++;
            }
            if (matches != 1) throw profileDenied();
            return subject.asText();
        } catch (TagtogException ex) { throw ex; }
        catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 401) {
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Sign in again with TAGTOG");
            }
            if (ex.getStatusCode().value() == 403) throw profileDenied();
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    private JsonNode profileGet(String path, String authorization) {
        String base = config.profileIamBaseUrl;
        if (base == null || base.isBlank()) base = config.iamBaseUrl;
        return unwrap(http.get().uri(endpoint(base, path)).header(HttpHeaders.AUTHORIZATION, authorization)
                .retrieve().body(JsonNode.class));
    }

    private static TagtogException profileDenied() {
        return new TagtogException(403, "CRM_ACCESS_DENIED", "Current TAGTOG permissions do not allow CRM access");
    }

    public void requireSuperAdmin(String authorization) {
        platformAdministrator(authorization);
    }

    private JsonNode platformAdministrator(String authorization) {
        config.requireEnabled();
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 8192)
            throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Central administrator login required");
        try {
            JsonNode access = post("/api/sso/introspect", Map.of("clientId", config.clientId,
                    "clientSecret", config.clientSecret, "token", authorization.substring(7)));
            JsonNode user = access.path("user");
            boolean admin = false;
            for (JsonNode role : user.path("roles"))
                if ("SUPER_ADMIN".equals(role.isTextual() ? role.asText() : role.path("code").asText())) admin = true;
            if (!admin || !access.path("active").asBoolean(false) || !access.path("hasSystemAccess").asBoolean(false)
                    || !access.path("platformAdmin").asBoolean(false) || !access.path("companyId").isNull())
                throw new TagtogException(403, "CENTRAL_ADMIN_REQUIRED", "Central SUPER_ADMIN role required");
            return user;
        } catch (TagtogException ex) { throw ex;
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError())
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Central administrator login required");
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    public record StaffIdentity(long actorId, String email, String name) {}

    public StaffIdentity crmStaff(String authorization, String subject) {
        JsonNode admin = platformAdministrator(authorization);
        long actor = admin.path("id").asLong(0);
        if (actor < 1 || String.valueOf(actor).equals(subject)) {
            throw new TagtogException(403, "CENTRAL_ADMIN_REQUIRED", "Select a company staff member");
        }
        try {
            JsonNode staff = unwrap(http.get().uri(endpoint("/api/users/" + subject
                    + "/staff-entitlements?companyId=" + config.companyId)).header(HttpHeaders.AUTHORIZATION, authorization)
                    .retrieve().body(JsonNode.class));
            TagtogCompanyScope.requireAccess(config, staff);
            boolean enabled = false;
            for (JsonNode app : staff.path("applications")) {
                if (app.isTextual() && "CRM".equals(app.textValue())) enabled = true;
            }
            if (!subject.equals(staff.path("subject").textValue()) || !enabled) {
                throw new TagtogException(403, "CRM_STAFF_NOT_ENTITLED", "Staff member has no CRM access");
            }
            return verifiedStaffIdentity(actor, staff);
        } catch (TagtogException ex) { throw ex;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404)
                throw new TagtogException(status, "CRM_STAFF_NOT_ENTITLED", "TAGTOG could not verify CRM staff access");
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    public StaffIdentity crmOfficeStaff(String authorization, String subject) {
        config.requireEnabled();
        if (authorization == null || !authorization.startsWith("Bearer ")
                || authorization.length() <= 7 || authorization.length() > 8192) {
            throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Sign in with TAGTOG");
        }
        try {
            JsonNode actor = profileGet("/api/me", authorization);
            JsonNode actorId = actor.path("id");
            if (!actorId.isIntegralNumber() || !actorId.canConvertToLong() || actorId.longValue() <= 0
                    || !"ACTIVE".equals(actor.path("status").textValue())) {
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "An active TAGTOG session is required");
            }
            JsonNode actorType = actor.get("actorType");
            if ((actorType != null && !"HUMAN".equals(actorType.textValue()))
                    || !actor.path("officeAdmin").isBoolean() || !actor.path("officeAdmin").booleanValue()
                    || actor.path("platformAdmin").asBoolean(false) || actor.path("passwordChangeRequired").asBoolean(false)
                    || subject.equals(actorId.asText())) throw officeStaffDenied();
            TagtogCompanyScope.requireIdentity(config, actor);

            // IAM independently checks the caller's current office grant when returning its roster.
            JsonNode directory = profileGet("/api/office/staff", authorization);
            TagtogCompanyScope.requireIdentity(config, directory);
            if (!includesCrm(directory.path("applications"))) throw officeStaffDenied();
            JsonNode roster = directory.path("users");
            if (!roster.isArray()) throw unavailable();

            JsonNode staff = null;
            for (JsonNode member : roster) {
                JsonNode memberId = member.path("id");
                if (!memberId.isIntegralNumber() || !memberId.canConvertToLong() || !subject.equals(memberId.asText())) continue;
                if (staff != null) throw unavailable();
                staff = member;
            }
            if (staff == null || !"ACTIVE".equals(staff.path("status").textValue())
                    || !staff.path("officeAdmin").isBoolean() || staff.path("officeAdmin").booleanValue()
                    || staff.path("platformAdmin").asBoolean(false)) throw officeStaffDenied();

            JsonNode policy = staff.path("packageAccess");
            JsonNode applications = policy.path("applications");
            boolean allowed = switch (policy.path("mode").asText()) {
                case "FOLLOW_PACKAGE" -> applications.isArray() && applications.isEmpty();
                case "RESTRICTED" -> includesCrm(applications);
                default -> false;
            };
            if (!allowed) throw officeStaffDenied();
            return verifiedStaffIdentity(actorId.longValue(), staff);
        } catch (TagtogException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 401) {
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Sign in again with TAGTOG");
            }
            if (ex.getStatusCode().value() == 403) throw officeStaffDenied();
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    private static boolean includesCrm(JsonNode applications) {
        if (!applications.isArray()) return false;
        for (JsonNode application : applications) {
            if ("CRM".equals(application.textValue())) return true;
        }
        return false;
    }

    private static StaffIdentity verifiedStaffIdentity(long actor, JsonNode staff) {
        String email = staff.path("email").asText("").strip().toLowerCase(Locale.ROOT);
        String name = staff.path("fullName").asText("").strip();
        if (email.length() > 255 || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+") || name.isEmpty() || name.length() > 255) {
            throw new TagtogException(422, "CRM_STAFF_IDENTITY_INVALID", "Check the staff name and email in TAGTOG");
        }
        return new StaffIdentity(actor, email, name);
    }

    private static TagtogException officeStaffDenied() {
        return new TagtogException(403, "CRM_OFFICE_STAFF_NOT_ENTITLED",
                "An office administrator must select an active staff member with CRM access in their office");
    }

    public void requireActiveIdentity(String authorization, String subject) {
        config.requireEnabled();
        try {
            JsonNode user = unwrap(http.get().uri(endpoint("/api/users/" + subject))
                    .header(HttpHeaders.AUTHORIZATION, authorization).retrieve().body(JsonNode.class));
            if (!subject.equals(user.path("id").asText()) || !"ACTIVE".equals(user.path("status").asText()))
                throw new TagtogException(403, "IAM_USER_INACTIVE", "Select an active existing central user");
            TagtogCompanyScope.requireIdentity(config, user);
        } catch (TagtogException ex) { throw ex;
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 404)
                throw new TagtogException(404, "IAM_USER_MISSING", "Central user not found");
            if (ex.getStatusCode().is4xxClientError())
                throw new TagtogException(401, "CENTRAL_LOGIN_REQUIRED", "Central administrator login required");
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    private JsonNode post(String path, Map<String, String> body) {
        config.requireEnabled();
        try {
            return unwrap(http.post().uri(endpoint(path)).body(body).retrieve().body(JsonNode.class));
        } catch (TagtogException ex) { throw ex;
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().is4xxClientError())
                throw new TagtogException(401, "SSO_INVALID", "Central session is invalid or expired");
            throw unavailable();
        } catch (RuntimeException ex) { throw unavailable(); }
    }

    private URI endpoint(String path) {
        return endpoint(config.iamBaseUrl, path);
    }

    private URI endpoint(String base, String path) {
        URI uri = URI.create(base);
        boolean local = "127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()) || "::1".equals(uri.getHost());
        if (uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && local))) throw unavailable();
        return URI.create(base.replaceAll("/+$", "") + path);
    }

    private JsonNode unwrap(JsonNode response) {
        if (response == null || !response.hasNonNull("data")) throw unavailable();
        return response.get("data");
    }
    private TagtogException unavailable() {
        return new TagtogException(503, "IAM_UNAVAILABLE", "Central access verification is unavailable");
    }
}
