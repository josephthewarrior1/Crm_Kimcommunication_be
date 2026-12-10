package com.crm.service;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.integration.ProjectConnectorConfig;
import com.crm.integration.ProjectConnectorRequest;
import com.crm.integration.ProjectConnectorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Connector and merge against current migrations on a fresh, disposable local database. */
@EnabledIfEnvironmentVariable(named = "CRM_MERGE_TEST_URL", matches = "jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/merge_test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseMergeConnectorTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AppUser actor = AppUser.builder().id(1L).roles(Set.of(Role.ADMIN)).build();
    private final UUID crmDataset = UUID.randomUUID();
    private final UUID pmsDataset = UUID.randomUUID();
    private final UUID emsDataset = UUID.randomUUID();
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private DatabaseMergeService merge;
    private ProjectConnectorService connector;

    @BeforeAll
    void migrate() throws Exception {
        var ds = new DriverManagerDataSource(System.getenv("CRM_MERGE_TEST_URL"), "merge_test", "merge_test_local_only");
        db = new JdbcTemplate(ds);
        assertEquals("merge_test", db.queryForObject("SELECT current_database()", String.class));
        assertTrue(db.queryForObject("SELECT to_regclass('public.databasechangelog') IS NULL", Boolean.class),
                "Connector merge integration requires a fresh disposable database");
        var liquibase = new SpringLiquibase();
        liquibase.setDataSource(ds);
        liquibase.setDefaultSchema("public");
        liquibase.setChangeLog("classpath:db/changelog/db.changelog-master.yaml");
        liquibase.afterPropertiesSet();

        db.execute("CREATE SCHEMA tagtog");
        db.execute("CREATE TABLE tagtog.instance_owner(id bigint PRIMARY KEY, application text, company_id bigint, dataset_id uuid)");
        db.update("INSERT INTO tagtog.instance_owner VALUES (1,'CRM',1,?)", crmDataset);
        db.execute("CREATE ROLE merge_clone_principal NOLOGIN");
        db.execute("GRANT USAGE ON SCHEMA tagtog TO merge_clone_principal");
        db.execute("GRANT SELECT ON tagtog.instance_owner TO merge_clone_principal");
        db.execute("""
                GRANT SELECT,INSERT,UPDATE,DELETE ON databases,companies,database_emails,event_participants,
                  event_participant_activities,flagged_identities,removal_requests,database_merge_audits TO merge_clone_principal
                """);
        db.execute("GRANT USAGE,SELECT ON ALL SEQUENCES IN SCHEMA public TO merge_clone_principal");
        db.execute("GRANT SELECT,UPDATE(database_id,email_id,managed) ON tagtog_crm_person_links TO merge_clone_principal");
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        merge = new DatabaseMergeService(db, json);
        var config = new ProjectConnectorConfig(new com.crm.tagtog.TagtogProperties(), db) {
            @Override public Scope scope() {
                return new Scope(1, crmDataset, pmsDataset, emsDataset);
            }
        };
        connector = new ProjectConnectorService(db, json, config, mock(AuditLogService.class));
    }

    @Test
    void rebindsDuplicateAddressKeepsProvenanceAndSyncsAttendanceWithoutReplacingManualFields() {
        var original = registration("Budi Santoso", "shared@example.test", "Source title", null);
        sync(1, 0, original);
        long source = id("SELECT database_id FROM tagtog_crm_person_links WHERE source_person_key='participant:1'");
        long oldEmail = id("SELECT email_id FROM tagtog_crm_person_links WHERE source_person_key='participant:1'");
        long enrollment = id("SELECT participant_id FROM tagtog_crm_registration_links WHERE pms_project_id=1");
        long target = contact("COMPANY");
        long targetEmail = email(target, "Shared@Example.Test");
        long otherEmail = email(target, "other@example.test");
        insertLink(1, "COMPANY", "legacy-linked-target", target, null, false);

        assertFalse(db.queryForObject("SELECT has_table_privilege('merge_clone_principal','tagtog_crm_person_links','UPDATE')", Boolean.class));
        assertFalse(db.queryForObject("SELECT has_column_privilege('merge_clone_principal','tagtog_crm_person_links','profile_snapshot','UPDATE')", Boolean.class));
        assertFalse(db.queryForObject("SELECT has_table_privilege('merge_clone_principal','tagtog_crm_person_links','INSERT,DELETE')", Boolean.class));
        var preview = execute(target, source, null);
        assertEquals(List.of(), preview.get("conflicts"));
        assertEquals(2, preview.get("connectorPersonLinksPreserved"));
        assertTrue(preview.get("warnings").toString().contains("Future sync preserves the merged CRM profile"));
        assertEquals(oldEmail, id("SELECT email_id FROM tagtog_crm_person_links WHERE source_person_key='participant:1'"));
        String token = (String) preview.get("previewToken");
        var applied = execute(target, source, token);
        assertEquals("merged", applied.get("status"));
        assertEquals("merged", execute(target, source, token).get("status"));
        assertEquals(target, id("SELECT database_id FROM tagtog_crm_person_links WHERE source_person_key='participant:1'"));
        assertEquals(target, id("SELECT database_id FROM tagtog_crm_person_links WHERE source_person_key='legacy-linked-target'"));
        assertEquals(targetEmail, id("SELECT email_id FROM tagtog_crm_person_links WHERE source_person_key='participant:1'"));
        assertEquals(otherEmail, id("SELECT id FROM database_emails WHERE database_id=" + target + " AND email='other@example.test'"));
        assertEquals("shared@example.test", db.queryForObject("SELECT email FROM database_emails WHERE id=?", String.class, targetEmail));
        assertEquals(0L, id("SELECT count(*) FROM database_emails WHERE id=" + oldEmail));
        assertEquals(false, db.queryForObject("SELECT managed FROM tagtog_crm_person_links WHERE source_person_key='participant:1'", Boolean.class));
        assertEquals(enrollment, id("SELECT participant_id FROM tagtog_crm_registration_links WHERE pms_project_id=1"));
        assertEquals(target, db.queryForObject("SELECT database_id FROM event_participants WHERE id=?", Long.class, enrollment));
        assertEquals(1L, id("SELECT count(*) FROM database_merge_audits WHERE source_id=" + source));
        assertEquals(1L, id("""
                SELECT count(*) FROM database_merge_audits a,
                  jsonb_array_elements(a.before_snapshot->'connectorPersonLinks') AS link
                WHERE link->>'source_person_key'='participant:1' AND link->>'managed'='true'
                  AND link->'profile_snapshot'->>'job_title'='Source title'
                  AND link->'email_snapshot'->>'email'='shared@example.test'
                """));

        sync(1, 1, registration("Updated EMS Name", "updated@example.test", "New EMS title",
                new ProjectConnectorRequest.Attendance("PRESENT", "2026-12-09T07:00:00Z", null)));
        assertEquals("Budi", db.queryForObject("SELECT first_name FROM databases WHERE id=?", String.class, target));
        assertEquals("Manual title", db.queryForObject("SELECT job_title FROM databases WHERE id=?", String.class, target));
        assertEquals("shared@example.test", db.queryForObject("SELECT email FROM database_emails WHERE id=?", String.class, targetEmail));
        assertEquals("attended", db.queryForObject("SELECT attendance_status FROM event_participants WHERE id=?", String.class, enrollment));
        assertEquals(enrollment, id("SELECT participant_id FROM tagtog_crm_registration_links WHERE pms_project_id=1"));
    }

    @Test
    void preservesDistinctLinkedEmailAndRejectsChangedPreview() {
        long target = contact("PARTICIPANT"), source = contact("PARTICIPANT");
        long sourceEmail = email(source, "participant@example.test");
        var old = execute(target, source, null);
        insertLink(1, "PARTICIPANT", "different-address", source, sourceEmail, true);
        assertConflict(() -> execute(target, source, (String) old.get("previewToken")));
        String token = (String) execute(target, source, null).get("previewToken");
        assertEquals("merged", execute(target, source, token).get("status"));
        assertEquals(sourceEmail, id("SELECT email_id FROM tagtog_crm_person_links WHERE source_person_key='different-address'"));
        assertEquals(target, db.queryForObject("SELECT database_id FROM database_emails WHERE id=?", Long.class, sourceEmail));
    }

    @Test
    void rejectsForeignTenantWrongDestinationAndUnrelatedEmailOwner() {
        long target = contact("COMPANY"), source = contact("COMPANY"), unrelated = contact("COMPANY");
        long sourceEmail = email(source, "isolated@example.test");
        insertLink(2, "COMPANY", "wrong-scope", source, sourceEmail, false);
        assertConflict(() -> execute(target, source, null));
        db.update("UPDATE tagtog_crm_person_links SET company_id=1,destination='PARTICIPANT' WHERE source_person_key='wrong-scope'");
        assertConflict(() -> execute(target, source, null));
        db.update("UPDATE tagtog_crm_person_links SET database_id=?,destination='COMPANY' WHERE source_person_key='wrong-scope'", unrelated);
        assertConflict(() -> execute(target, source, null));
        assertEquals(source, db.queryForObject("SELECT database_id FROM database_emails WHERE id=?", Long.class, sourceEmail));
    }

    @Test
    void rejectsAmbiguousLinkedEmailAndRollsBackWhenAuditCannotBeWritten() {
        long target = contact("COMPANY"), source = contact("COMPANY");
        long sourceEmail = email(source, "first@example.test, second@example.test");
        insertLink(1, "COMPANY", "rollback-link", source, sourceEmail, true);
        assertConflict(() -> execute(target, source, null));
        db.update("UPDATE database_emails SET email='single@example.test' WHERE id=?", sourceEmail);
        String token = (String) execute(target, source, null).get("previewToken");
        db.execute("REVOKE INSERT ON database_merge_audits FROM merge_clone_principal");
        try {
            assertThrows(org.springframework.dao.DataAccessException.class, () -> execute(target, source, token));
        } finally {
            db.execute("GRANT INSERT ON database_merge_audits TO merge_clone_principal");
        }
        assertEquals(source, id("SELECT database_id FROM tagtog_crm_person_links WHERE source_person_key='rollback-link'"));
        assertEquals(sourceEmail, id("SELECT email_id FROM tagtog_crm_person_links WHERE source_person_key='rollback-link'"));
        assertEquals(true, db.queryForObject("SELECT managed FROM tagtog_crm_person_links WHERE source_person_key='rollback-link'", Boolean.class));
        assertEquals(source, db.queryForObject("SELECT database_id FROM database_emails WHERE id=?", Long.class, sourceEmail));
        assertEquals(0L, id("SELECT count(*) FROM database_merge_audits WHERE source_id=" + source));
    }

    private Map<String, Object> execute(long target, long source, String token) {
        return tx.execute(status -> {
            db.execute("SET LOCAL ROLE merge_clone_principal");
            var request = new DatabaseMergeService.MergeRequest(target, source, Map.of("first_name", "target", "job_title", "target"), Map.of(), token);
            return merge.merge(request, actor, token != null);
        });
    }

    private void sync(long projectId, long version, ProjectConnectorRequest.Registration registration) {
        var request = new ProjectConnectorRequest(projectId, (version == 0 ? "a" : "b").repeat(64), version, projectId,
                null, null, new ProjectConnectorRequest.Project("Synthetic Merge QA", "2026-12-09", "2026-12-10"),
                List.of(registration), List.of(), "COMPANY");
        tx.execute(status -> connector.apply(request, actor));
    }

    private ProjectConnectorRequest.Registration registration(String name, String email, String jobTitle,
                                                              ProjectConnectorRequest.Attendance attendance) {
        return new ProjectConnectorRequest.Registration(1L, 1L, name, email, "08123456789",
                null, jobTitle, null, "ACCEPTED", attendance);
    }

    private long contact(String destination) {
        return db.queryForObject("""
                INSERT INTO databases(first_name,last_name,mobile_phone,job_title,database_destination,created_by_user_id,
                  database_type,source,is_active,created_at,updated_at)
                VALUES ('Budi','Santoso','08123456789','Manual title',?,1,'unknown','event_registration',true,LOCALTIMESTAMP,LOCALTIMESTAMP)
                RETURNING id
                """, Long.class, destination);
    }

    private long email(long contactId, String address) {
        return db.queryForObject("INSERT INTO database_emails(database_id,email,email_type,is_corporate,created_at) VALUES (?,?,'company',true,LOCALTIMESTAMP) RETURNING id",
                Long.class, contactId, address);
    }

    private void insertLink(long tenant, String destination, String key, long contactId, Long emailId, boolean managed) {
        db.update("""
                INSERT INTO tagtog_crm_person_links(company_id,ems_dataset_id,destination,source_person_key,database_id,email_id,managed)
                VALUES (?,?,?,?,?,?,?)
                """, tenant, emsDataset, destination, key, contactId, emailId, managed);
    }

    private long id(String sql) {
        return db.queryForObject(sql, Long.class);
    }

    private void assertConflict(org.junit.jupiter.api.function.Executable action) {
        assertEquals(409, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
}
