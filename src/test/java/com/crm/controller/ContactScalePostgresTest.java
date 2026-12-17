package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Database;
import com.crm.domain.AttendanceStatus;
import com.crm.domain.Event;
import com.crm.domain.EventParticipant;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import com.crm.repository.PostgresContactSearch;
import com.crm.service.SecurityHelper;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Opt in with a NEW disposable loopback database. Liquibase creates the production schema before the test. */
@DataJpaTest(showSql = false, properties = {
        "spring.datasource.url=${CRM_SCALE_TEST_URL}",
        "spring.datasource.username=${CRM_TEST_PG_USER}",
        "spring.datasource.password=${CRM_TEST_PG_PASSWORD}",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.liquibase.enabled=true",
        "spring.sql.init.mode=never"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRM_SCALE_TEST_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/crm_scale_test")
class ContactScalePostgresTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired DatabaseRepository databases;
    @Autowired EventParticipantRepository participants;
    @Autowired EntityManager em;

    @Test void eventCardsUseOnlyAggregateRowsOnPostgres() {
        var event = Event.builder().name("Event counts").build();
        var contact = Database.builder().firstName("Test").build();
        em.persist(event);
        em.persist(contact);
        em.persist(EventParticipant.builder().event(event).database(contact)
                .attendanceStatus(AttendanceStatus.attended).build());
        em.flush();
        em.clear();
        var rows = participants.countForEventList(List.of(event.getId()));
        assertEquals(1, rows.size());
        assertEquals(1, rows.get(0).getRegisteredCount());
        assertEquals(1, rows.get(0).getOnLocationCount());
        assertEquals(0, em.unwrap(Session.class).getStatistics().getEntityCount());
    }

    @Test void listAndFacetsReturnTheSameResultsWithOnlyOnePageOfDetails() throws Exception {
        assertEquals("crm_scale_test", jdbc.queryForObject("select current_database()", String.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from databases", Integer.class));
        jdbc.execute("""
                insert into groups (id, name, created_at, updated_at)
                    select n, 'Group ' || n, now(), now() from generate_series(1,1126) n;
                insert into companies (id, group_id, name, brand_name, city, address, office_phone, industry, website, created_at, updated_at)
                    select n, 1 + n % 1126, 'Company ' || n, 'Brand ' || n, 'City ' || (n%30),
                        'Main Road', '5555', 'Sector ' || (n%10), 'example.org', now(), now() from generate_series(1,2847) n;
                insert into databases (id, database_destination, company_id, is_active, salutation, first_name,
                        last_name, position_level, job_title, mobile_phone, created_at, updated_at)
                    select n, 'COMPANY', 1 + n % 2847, true, 'Ms', 'First ' || n, 'Last', 'Staff', 'Tester',
                        '0812' || n, now(), now() from generate_series(1,12033) n;
                insert into database_emails (database_id, database_destination, email, email_type, is_corporate, is_primary, is_verified, created_at)
                    select 1 + (n-1) % 12033, 'COMPANY', 'user' || n || '@example.org', 'company',
                           true, false, false, now() from generate_series(1,14406) n;
                analyze databases; analyze database_emails; analyze companies;
                """);
        var controller = new DatabaseController();
        var auth = mock(SecurityHelper.class);
        when(auth.getAuthenticatedUser("test")).thenReturn(AppUser.builder().id(1L).build());
        ReflectionTestUtils.setField(controller, "securityHelper", auth);
        ReflectionTestUtils.setField(controller, "databaseRepository", databases);
        var search = new PostgresContactSearch(jdbc);
        assertTrue(search.supported());
        // Compare the two paths with the same records, database driver and page detail loader.
        var reference = measure(controller, null);
        var actual = measure(controller, search);
        assertEquals(reference, actual);
        assertEquals(12033, actual.get("total"));
        assertEquals(10, ((List<?>) actual.get("items")).size());
        var criteria = new PostgresContactSearch.Criteria("user1", null, null, null, null, null, null, "all", "company");
        var expected = search.page(criteria, "firstName", "desc", 12033, 0).ids();
        assertTrue(expected.size() > 250 && expected.size() < 12033);
        assertEquals(expected, search.exportIds(criteria, "firstName", "desc"));

        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(controller, "entityManager", em);
        ReflectionTestUtils.setField(controller, "response", response);
        ReflectionTestUtils.setField(controller, "json", json);
        controller.exportDatabases("user1", null, null, null, null, null, null, "all", "firstName", "desc", "company", "test");
        var export = json.readTree(response.getContentAsByteArray());
        assertEquals(expected.size(), export.get("total").asInt());
        assertEquals(expected.size(), export.get("items").size());
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i).longValue(), export.at("/items/" + i + "/id").asLong());
        assertEquals(0, em.unwrap(Session.class).getStatistics().getEntityCount());
    }

    private Map<?, ?> measure(DatabaseController controller, PostgresContactSearch search) {
        em.clear();
        ReflectionTestUtils.setField(controller, "postgresSearch", search);
        var bean = ManagementFactory.getThreadMXBean();
        var tracker = bean instanceof com.sun.management.ThreadMXBean t && t.isThreadAllocatedMemoryEnabled() ? t : null;
        long start = tracker == null ? 0 : tracker.getCurrentThreadAllocatedBytes();
        var result = (Map<?, ?>) controller.getDatabasesList(null, null, null, null, null, null, null,
                "all", "id", "asc", 1, 10, "company", "test").getBody();
        var options = (Map<?, ?>) controller.getDatabaseFilterOptions(null, null, null, null, null, null,
                null, "all", "company", "test").getBody();
        if (tracker != null) {
            System.out.printf("Contact list + facets [%s] allocated %.2f MiB on request thread%n",
                    search == null ? "fallback" : "postgres", (tracker.getCurrentThreadAllocatedBytes()-start)/1048576.0);
        }
        var comparable = new java.util.HashMap<Object, Object>(result);
        comparable.put("items", ((List<?>) result.get("items")).stream().map(d -> ((Database) d).getId()).toList());
        comparable.put("options", options);
        // At most one contact, two emails, one company and one group per displayed row.
        assertTrue(em.unwrap(Session.class).getStatistics().getEntityCount() <= 50);
        return comparable;
    }
}
