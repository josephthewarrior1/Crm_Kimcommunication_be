package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Company;
import com.crm.domain.CompanyBranch;
import com.crm.domain.Database;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.FlagReason;
import com.crm.domain.FlagStatus;
import com.crm.repository.FlaggedIdentityRepository;
import org.springframework.data.domain.PageRequest;
import com.crm.domain.AttendanceStatus;
import com.crm.domain.Event;
import com.crm.domain.EventParticipant;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import com.crm.repository.PostgresContactSearch;
import com.crm.domain.DatabaseDestination;
import com.crm.service.EventContactPicker;
import com.crm.service.EventAssignmentService;
import com.crm.service.EventContactPicker.Filters;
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
    @Autowired FlaggedIdentityRepository flags;
    @Autowired EventParticipantRepository participants;
    @Autowired EntityManager em;

    @Test void splitPicksOnlyMatchingRowsAndPreservesDecisionsNotesAndOtherEvents() {
        var event = Event.builder().name("Split").build();
        var other = Event.builder().name("Other").build();
        em.persist(event);
        em.persist(other);
        List<String> notes = List.of("[Origin: Request] Test", "[PIC: Original] Keep", "[Reminder: later]");
        for (var text : notes) {
            var contact = Database.builder().firstName("Test").isActive(true).build();
            em.persist(contact);
            em.persist(EventParticipant.builder().event(event).database(contact).notes(text)
                    .confirmationStatus("decline").preEventApprovalStatus("approve").build());
            em.persist(EventParticipant.builder().event(other).database(contact).notes(text).build());
        }
        em.flush();
        em.clear();
        var split = new EventAssignmentService(jdbc);
        var names = List.of("First", "Second $1");
        String sql = "select notes from event_participants where event_id = ? order by id";
        assertEquals(2, split.split(event.getId(), names, true));
        assertEquals(List.of("[PIC: First] [Origin: Request] Test", "[PIC: Original] Keep", "[PIC: Second $1] [Reminder: later]"),
                jdbc.queryForList(sql, String.class, event.getId()));
        assertEquals(0, split.split(event.getId(), names, true));
        assertEquals(3, split.split(event.getId(), names, false));
        assertEquals(List.of("[PIC: First] [Origin: Request] Test", "[PIC: Second $1] Keep", "[PIC: First] [Reminder: later]"),
                jdbc.queryForList(sql, String.class, event.getId()));
        assertEquals(notes, jdbc.queryForList(sql, String.class, other.getId()));
        for (var row : participants.findByEventId(event.getId())) {
            assertEquals("approve", row.getPreEventApprovalStatus());
            assertEquals("decline", row.getConfirmationStatus());
        }
    }

    @Test void availableCandidatesRespectDestinationHistoryAndVisibility() {
        var target = Event.builder().name("Current").syncDestination(DatabaseDestination.PARTICIPANT).build();
        var past = Event.builder().name("Past").build();
        var hidden = Event.builder().name("Not accessible").build();
        List.of(target, past, hidden).forEach(em::persist);
        var available = Database.builder().databaseDestination(DatabaseDestination.PARTICIPANT)
                .isActive(true).institutionName("Campus").organizationIndustry("Academia").firstName("Adam").build();
        var existing = Database.builder().databaseDestination(DatabaseDestination.PARTICIPANT)
                .isActive(true).institutionName("Already here").firstName("Adam").build();
        var corporate = Database.builder().databaseDestination(DatabaseDestination.COMPANY)
                .isActive(true).firstName("Adam").build();
        var inactive = Database.builder().databaseDestination(DatabaseDestination.PARTICIPANT)
                .isActive(false).institutionName("Inactive").firstName("Adam").build();
        List.of(available, existing, corporate, inactive).forEach(em::persist);
        for (Event event : List.of(past, hidden)) {
            em.persist(EventParticipant.builder().event(event).database(available).build());
        }
        em.persist(EventParticipant.builder().event(target).database(existing).build());
        em.flush();
        em.clear();
        var picker = new EventContactPicker(em, databases);
        var visible = List.of(target, past);
        var page = picker.find(target, visible, new Filters(null, null, null, null, null, null, 1, 25));
        assertEquals(1, page.total());
        assertEquals(List.of("Campus"), page.filterOptions().companies());
        assertEquals(List.of("Academia"), page.filterOptions().industries());
        assertEquals(available.getId(), page.items().get(0).database().getId());
        assertEquals(List.of(available.getId()), picker.matchingIds(target, visible,
                new Filters(null, null, null, null, null, null, 1, 25)));
        assertTrue(picker.matchingIds(target, visible, new Filters(null, null, null, null, null, hidden.getId(), 1, 25)).isEmpty());
        assertEquals(List.of(new EventContactPicker.Invitation(past.getId(), "Past")), page.items().get(0).invitedEvents());
        assertEquals(page.items().get(0).invitedEvents(), page.filterOptions().invitedEvents());
        assertEquals(0, picker.find(target, visible, new Filters(null, null, null, null, null, hidden.getId(), 1, 25)).total());
        assertEquals(1, picker.find(target, visible, new Filters("campus", "Campus", null, "academia", null, past.getId(), 1, 25)).total());
        target.setSyncDestination(DatabaseDestination.COMPANY);
        var company = picker.find(target, visible, new Filters(null, null, null, null, null, null, 1, 25));
        assertEquals(1, company.total());
        assertEquals(corporate.getId(), company.items().get(0).database().getId());
        target.setSyncDestination(DatabaseDestination.BOTH);
        assertThrows(IllegalArgumentException.class, () -> picker.find(target, visible, new Filters(null, null, null, null, null, null, 1, 25)));
    }

    @Test void candidateCityUsesTheAssignedBranchEvenWhenItsCityIsEmpty() {
        var target = Event.builder().name("City filter").syncDestination(DatabaseDestination.COMPANY).build();
        var company = Company.builder().name("Two locations").city("Jakarta").build();
        em.persist(target);
        em.persist(company);
        var branch = CompanyBranch.builder().name("Branch").companyId(company.getId()).city("Bandung").build();
        em.persist(branch);
        var branchContact = Database.builder().firstName("Branch").company(company).branch(branch)
                .isActive(true).databaseDestination(DatabaseDestination.COMPANY).build();
        var hqContact = Database.builder().firstName("HQ").company(company)
                .isActive(true).databaseDestination(DatabaseDestination.COMPANY).build();
        em.persist(branchContact);
        em.persist(hqContact);
        em.flush();
        em.clear();
        var picker = new EventContactPicker(em, databases);
        var visible = List.of(target);
        var bandung = new Filters(null, null, null, null, " bandung ", null, 1, 25);
        var jakarta = new Filters(null, null, null, null, "Jakarta", null, 1, 25);
        var all = new Filters(null, null, null, null, null, null, 1, 25);
        assertEquals(List.of(branchContact.getId()), picker.matchingIds(target, visible, bandung));
        assertEquals(List.of(hqContact.getId()), picker.matchingIds(target, visible, jakarta));
        assertEquals(List.of("Bandung", "Jakarta"), picker.find(target, visible, all).filterOptions().cities());
        em.find(CompanyBranch.class, branch.getId()).setCity(null);
        em.flush();
        em.clear();
        assertEquals(List.of(hqContact.getId()), picker.matchingIds(target, visible, jakarta));
        assertEquals(0, picker.find(target, visible, bandung).total());
        assertEquals(List.of("Jakarta"), picker.find(target, visible, all).filterOptions().cities());
    }

    @Test void flaggedSearchLimitsDetailsAndKeepsAllStatusTotals() {
        var database = Database.builder().firstName("Only").lastName("Test").isActive(false).build();
        em.persist(database);
        var target = FlaggedIdentity.builder().flagReason(FlagReason.duplicate_email)
                .database(database).emailUsed("Tagged@Example.org").status(FlagStatus.confirmed).build();
        em.persist(target);
        for (int i = 0; i < 20; i++) em.persist(FlaggedIdentity.builder()
                .nameUsed("Check " + i).status(FlagStatus.suspected).build());
        em.flush();
        em.clear();
        var page = PageRequest.of(0, 10);
        var ids = flags.pageIds("tagged@", "confirmed", "duplicate_email", page);
        assertEquals(List.of(target.getId()), ids.getContent());
        assertEquals(database.getId(), flags.pageDetails(ids.getContent()).get(0).getDatabase().getId());
        assertEquals(List.of(database.getId()), databases.searchFlagProfileIds("only test", page).getContent());
        assertEquals(0, flags.pageIds("%", "", "", page).getTotalElements());
        assertEquals(21, flags.pageIds("", "", "", page).getTotalElements());
        assertEquals(10, flags.pageIds("", "", "", page).getContent().size());
        assertTrue(flags.statusCounts().containsAll(List.of(
                new FlaggedIdentityRepository.StatusCount(FlagStatus.confirmed, 1),
                new FlaggedIdentityRepository.StatusCount(FlagStatus.suspected, 20))));
    }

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
        // An unmatched manual flag must not hydrate 12,033 contacts and all their emails.
        em.clear();
        assertTrue(databases.firstFlagMatchId("COMPANY", "", "unlisted@example.invalid").isEmpty());
        assertEquals(12033L, databases.firstFlagMatchId("COMPANY", "81212033", "").orElseThrow());
        assertEquals(2373L, databases.firstFlagMatchId("COMPANY", "", "user14406@example.org").orElseThrow());
        assertTrue(databases.firstFlagMatchId("PARTICIPANT", "81212033", "user14406@example.org").isEmpty());
        assertEquals(0, em.unwrap(Session.class).getStatistics().getEntityCount());

        var target = Event.builder().name("Candidate pager").syncDestination(DatabaseDestination.COMPANY).build();
        em.persist(target);
        em.flush();
        em.clear();
        var picker = new EventContactPicker(em, databases);
        var page = picker.find(target, List.of(), new Filters(null, null, null, null, null, null, 2, 25));
        assertEquals(12033, page.total());
        assertEquals(482, page.totalPages());
        assertEquals(25, page.items().size());
        assertEquals(2847, page.filterOptions().companies().size());
        assertTrue(em.unwrap(Session.class).getStatistics().getEntityCount() < 160, "only load one page of details");
        var exact = picker.find(target, List.of(), new Filters("First TESTER user12034@", "company 2", "Staff",
                "Sector 2", "City 2", null, 10, 200));
        assertEquals(1, exact.total());
        assertEquals(1L, exact.items().get(0).database().getId());
        assertEquals(1, exact.page());
        assertEquals(50, exact.size());
        assertEquals(0, picker.find(target, List.of(), new Filters("%_", null, null, null, null, null, 1, 25)).total());
        em.clear();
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
