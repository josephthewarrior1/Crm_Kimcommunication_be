package com.crm.tagtog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TagtogRoleManagementJdbcFixtureTest {
    private static final String ISSUER = "https://iam.example.test";
    private static final String TOKEN = "Bearer " + "c".repeat(42);
    private static final String DATASET = "cf79b5b4-5b54-4331-a5b2-9d2fbb34e412";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void writesNativeCollectionRowsAndRollsBackBothFieldsWhenAnyWriteFails() {
        try (var context = new AnnotationConfigApplicationContext(FixtureConfiguration.class)) {
            var db = context.getBean(JdbcTemplate.class);
            seed(db);
            var service = context.getBean(TagtogRoleManagementService.class);
            var before = service.read(TOKEN, "7", "10", "26");
            assertEquals(List.of("USER"), before.values().get("roles"));
            assertEquals(List.of("21"), before.values().get("allowedEventIds"));
            assertEquals(2, before.fields().size());

            assertThrows(DataIntegrityViolationException.class, () -> service.replace(TOKEN, "7", "10", "26",
                    body(before.version(), List.of("MANAGER"), List.of("23"))));
            var rolledBack = service.read(TOKEN, "7", "10", "26");
            assertEquals(before, rolledBack);

            var updated = service.replace(TOKEN, "7", "10", "26",
                    body(before.version(), List.of("MANAGER"), List.of("27")));
            assertEquals(List.of("MANAGER"), updated.values().get("roles"));
            assertEquals(List.of("27"), updated.values().get("allowedEventIds"));
            assertNotEquals(before.version(), updated.version());

            var revoked = service.replace(TOKEN, "7", "10", "26",
                    body(updated.version(), List.of(), List.of("27")));
            assertTrue(revoked.values().get("roles").isEmpty());
            assertEquals(List.of("27"), revoked.values().get("allowedEventIds"));
            assertEquals(2, db.queryForObject("SELECT count(*) FROM public.tagtog_identity_links", Integer.class));
            assertEquals("ADMIN", db.queryForObject("SELECT role FROM public.user_roles WHERE user_id=83", String.class));
            assertEquals(3, db.queryForObject("SELECT count(*) FROM public.events", Integer.class));
        }
    }

    private JsonNode body(String version, List<String> roles, List<String> events) {
        return json.valueToTree(Map.of("version", version, "values", Map.of("roles", roles, "allowedEventIds", events)));
    }

    private static void seed(JdbcTemplate db) {
        db.execute("CREATE SCHEMA tagtog");
        db.execute("CREATE TABLE tagtog.instance_owner(id bigint PRIMARY KEY, application varchar, company_id bigint, dataset_id uuid)");
        db.update("INSERT INTO tagtog.instance_owner VALUES (1,'CRM',7,CAST(? AS uuid))", DATASET);
        db.execute("CREATE TABLE public.app_users(id bigint PRIMARY KEY)");
        db.execute("CREATE TABLE public.events(id bigint PRIMARY KEY, name varchar)");
        db.execute("CREATE TABLE public.tagtog_identity_links(id bigint PRIMARY KEY, issuer varchar, subject varchar, crm_user_id bigint, link_version varchar, updated_at timestamp)");
        db.execute("CREATE TABLE public.user_roles(user_id bigint, role varchar, PRIMARY KEY(user_id,role))");
        db.execute("CREATE TABLE public.user_allowed_events(user_id bigint, event_id bigint CHECK (event_id <> 23), PRIMARY KEY(user_id,event_id))");
        db.update("INSERT INTO public.app_users VALUES (82),(83)");
        db.update("INSERT INTO public.events VALUES (21,'First fixture event'),(23,'Fixture write failure'),(27,'Another fixture event')");
        db.update("INSERT INTO public.tagtog_identity_links VALUES (3,?,'26',82,'fixture-link-26',CURRENT_TIMESTAMP),(4,?,'27',83,'fixture-link-27',CURRENT_TIMESTAMP)", ISSUER, ISSUER);
        db.update("INSERT INTO public.user_roles VALUES (82,'USER'),(83,'ADMIN')");
        db.update("INSERT INTO public.user_allowed_events VALUES (82,21)");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class FixtureConfiguration {
        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(
                    "jdbc:h2:mem:crm_management_permissions_fixture;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        TagtogRoleManagementService permissions(JdbcTemplate db) {
            TagtogProperties config = new TagtogProperties();
            config.enabled = true;
            config.issuer = ISSUER;
            config.clientId = "crm-fixture";
            config.clientSecret = "a".repeat(42);
            config.companyId = 7L;
            config.roleManagementEnabled = true;
            config.roleManagementSecret = "c".repeat(42);
            config.roleManagementDatasetId = DATASET;
            return new TagtogRoleManagementService(config, db);
        }
    }
}
