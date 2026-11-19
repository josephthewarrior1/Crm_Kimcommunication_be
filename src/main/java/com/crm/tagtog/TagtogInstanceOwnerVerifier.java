package com.crm.tagtog;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only ownership proof. Provisioning must claim an isolated database before application boot. */
@Component
@DependsOnDatabaseInitialization
public class TagtogInstanceOwnerVerifier {
    static final String QUERY = "SELECT id, application, company_id, dataset_id FROM tagtog.instance_owner";
    private final TagtogProperties config;
    private final JdbcTemplate database;
    public TagtogInstanceOwnerVerifier(TagtogProperties config, JdbcTemplate database) {
        this.config = config; this.database = database;
    }
    @PostConstruct public void verify() {
        if (!config.enabled) return;
        config.requireEnabled();
        List<Map<String,Object>> rows;
        try { rows = database.queryForList(QUERY); }
        catch (RuntimeException unavailable) { throw new IllegalStateException("CRM database company ownership could not be verified"); }
        if (rows.size() != 1 || !valid(rows.get(0)))
            throw new IllegalStateException("CRM database does not belong to the configured company");
    }
    private boolean valid(Map<String,Object> row) {
        return row.get("id") instanceof Number id && id.longValue() == 1L
                && "CRM".equals(row.get("application"))
                && row.get("company_id") instanceof Number company && company.longValue() == config.companyId
                && row.get("dataset_id") instanceof UUID dataset && !dataset.equals(new UUID(0,0));
    }
}
