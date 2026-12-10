package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** This service accepts server-to-server IAM responses exclusively. */
@Component
public final class OfficeMembership implements NativeAdminGrant {
    private final JdbcTemplate database;
    private final String key;
    private final TagtogProperties config;

    public OfficeMembership(JdbcTemplate database, @Value("${CRM_OFFICE_BIND_KEY}") String key, TagtogProperties config) {
        if (key.length() < 32) throw new IllegalStateException("Database binding secret missing");
        this.database = database;
        this.key = key;
        this.config = config;
    }

    static long company(JsonNode claims) {
        var value = claims.path("companyId");
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) throw denied();
        return value.longValue();
    }

    static String nativeRole(JsonNode claims) {
        if (!"HUMAN".equals(claims.path("actorType").asText()) || claims.path("platformAdmin").asBoolean(false) ||
                !claims.path("active").asBoolean(false) || !claims.path("hasSystemAccess").asBoolean(false)) throw denied();
        return switch (claims.path("officeMemberRole").asText()) {
            case "OWNER" -> "ADMIN";
            // This is the initial non-admin role used by native provisionOfficeStaff.
            case "STAFF" -> "MANAGER";
            default -> throw denied();
        };
    }

    long provision(JsonNode claims) {
        JsonNode user = claims.path("user");
        String subject = user.path("id").asText();
        String email = user.path("email").asText("").strip().toLowerCase(Locale.ROOT);
        String name = user.path("fullName").asText("").strip();
        return provision(company(claims), subject, email, name, nativeRole(claims));
    }

    long provision(long office, String subject, String email, String name, String role) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Transaction required");
        if (!subject.matches("[1-9][0-9]{0,18}") || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+") ||
                email.length() > 255 || name.isBlank() || name.length() > 255 || !Set.of("ADMIN", "MANAGER").contains(role))
            throw denied();
        Long user = database.queryForObject("SELECT crm_control.ensure_actor(?,?,?,?,?,?,?)",
                Long.class, office, config.issuer, subject, email, name, role, key);
        Long bound = database.queryForObject("SELECT tagtog.office_id()", Long.class);
        Boolean correct = database.queryForObject("SELECT EXISTS (SELECT 1 FROM tagtog.instance_owner " +
                "WHERE id=1 AND application='CRM' AND company_id=? AND dataset_id <> '00000000-0000-0000-0000-000000000000'::uuid)",
                Boolean.class, office);
        if (user == null || user <= 0 || bound == null || bound != office || !Boolean.TRUE.equals(correct)) throw denied();
        return user;
    }

    static TagtogException denied() {
        return new TagtogException(403, "CRM_OFFICE_ACCESS_DENIED", "An active CRM office membership is required");
    }

    boolean explicitNativeAdmin(long userId) {
        return Boolean.TRUE.equals(database.queryForObject("SELECT crm_control.is_native_admin(?)", Boolean.class, userId));
    }

    @Override
    public void confirm(long userId) {
        // The trigger records an explicit role decision even when Hibernate skipped an unchanged ADMIN row.
        database.update("UPDATE public.user_roles SET role=role WHERE user_id=? AND role='ADMIN'", userId);
    }
}
