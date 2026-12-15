package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Company;
import com.crm.domain.CompanyBranch;
import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.DatabaseSource;
import com.crm.domain.FlagStatus;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.Group;
import com.crm.domain.PositionLevel;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.FlaggedIdentityRepository;
import com.crm.repository.PostgresContactSearch;
import com.crm.service.SecurityHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Opt in only with a disposable loopback PostgreSQL. All DDL and fixtures roll back together. */
@EnabledIfEnvironmentVariable(named = "CRM_TEST_PG_URL", matches = ".+")
class ContactPostgresTest {
    private final DatabaseController reference = new DatabaseController();
    private final DatabaseController postgres = new DatabaseController();
    private final DatabaseRepository pages = mock(DatabaseRepository.class);
    private final ObjectMapper json = new ObjectMapper();
    private Connection connection;
    private JdbcTemplate jdbc;

    @BeforeEach void setup() throws SQLException {
        String url = System.getenv("CRM_TEST_PG_URL");
        assertTrue(url.matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1)(?::[0-9]+)?/[a-zA-Z0-9_-]+(?:\\?sslmode=disable)?"),
                "Use a disposable local PostgreSQL database");
        connection = DriverManager.getConnection(url, System.getenv("CRM_TEST_PG_USER"), System.getenv("CRM_TEST_PG_PASSWORD"));
        connection.setAutoCommit(false);
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        String schema = "test_contacts_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("create schema " + schema);
        jdbc.execute("set local search_path to " + schema);
        assertEquals(schema, jdbc.queryForObject("select current_schema()", String.class));
        jdbc.execute("""
                create table groups (id bigint primary key, name text);
                create table companies (id bigint primary key, group_id bigint, name text, brand_name text,
                    industry text, website text, city text, address text, office_phone text);
                create table company_branches (id bigint primary key, company_id bigint, name text,
                    city text, address text, office_phone text);
                create table databases (id bigint primary key, database_destination text, is_active boolean,
                    company_id bigint, branch_id bigint, salutation text, first_name text, last_name text,
                    position_level text, job_title text, speciality_division text, mobile_phone text,
                    normalized_phone text, source text, institution_name text, participant_category text,
                    organization_group_name text, organization_brand_name text, organization_industry text,
                    organization_address text, organization_office_phone text, organization_size_revenue text,
                    organization_size_employee text, organization_branch_name text, organization_postal_code text,
                    organization_website text);
                create table database_emails (id bigserial primary key, database_id bigint, email text,
                    email_type text, is_corporate boolean);
                create table flagged_identities (id bigserial primary key, database_id bigint, status text)
                """);
        List<Database> contacts = fixtures();
        var flags = mock(FlaggedIdentityRepository.class);
        var all = mock(DatabaseRepository.class);
        var security = mock(SecurityHelper.class);
        when(security.getAuthenticatedUser("test")).thenReturn(AppUser.builder().id(1L).build());
        when(all.findAllWithSearchDetails()).thenReturn(contacts);
        when(flags.findAll()).thenReturn(List.of(
                FlaggedIdentity.builder().database(contacts.get(0)).status(FlagStatus.suspected).build(),
                FlaggedIdentity.builder().database(contacts.get(8)).status(FlagStatus.confirmed).build()));
        DatabaseSearchFixture.stubReadQueries(all, flags);
        when(pages.findSearchDetailsByIdIn(anyList())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            return contacts.stream().filter(d -> ids.contains(d.getId())).toList();
        });
        ReflectionTestUtils.setField(reference, "securityHelper", security);
        ReflectionTestUtils.setField(reference, "databaseRepository", all);
        ReflectionTestUtils.setField(postgres, "securityHelper", security);
        ReflectionTestUtils.setField(postgres, "databaseRepository", pages);
        ReflectionTestUtils.setField(postgres, "postgresSearch", new PostgresContactSearch(jdbc));
    }

    @AfterEach void rollback() throws SQLException {
        if (connection != null) {
            try (Connection c = connection) { c.rollback(); }
        }
    }

    private List<Database> fixtures() {
        Group group = Group.builder().id(20L).name("Group Alpha").build();
        jdbc.update("insert into groups values (?, ?)", group.getId(), group.getName());
        Company a = company(41L, group, "Manufaktur", "Kota Bandung");
        Company b = company(42L, group, "Financial Services", "Kabupaten Bogor");
        Company c = company(43L, group, "Telecommunications", "Bandung");
        CompanyBranch branch = CompanyBranch.builder().id(60L).companyId(a.getId()).name("Central")
                .city("Kota Administrasi Jakarta  Barat").address("Branch Street").officePhone("021-555").build();
        jdbc.update("insert into company_branches values (?, ?, ?, ?, ?, ?)", branch.getId(), branch.getCompanyId(),
                branch.getName(), branch.getCity(), branch.getAddress(), branch.getOfficePhone());
        var personal = DatabaseEmail.builder().email("demo@gmail.com").isCorporate(true).build();
        var work = DatabaseEmail.builder().email("work@example.test").emailType("Company").build();
        List<Database> contacts = List.of(
                Database.builder().id(1L).databaseDestination(DatabaseDestination.COMPANY).company(a).branch(branch)
                        .firstName("Ana").lastName("Smith").jobTitle("Manager").positionLevel(PositionLevel.MANAGERIAL_HEAD)
                        .salutation("Ms").mobilePhone("08123456").normalizedPhone("628123456").emails(List.of(personal, work))
                        .source(DatabaseSource.excel_import).specialityDivision("R&D").build(),
                Database.builder().id(2L).company(b).isActive(null).firstName("Ana").lastName("Jones")
                        .positionLevel(PositionLevel.STAFF).emails(List.of(personal)).build(),
                Database.builder().id(3L).company(c).firstName("Bill_100%").positionLevel(PositionLevel.UNKNOWN).build(),
                Database.builder().id(4L).databaseDestination(DatabaseDestination.PARTICIPANT).lastName("Tono")
                        .institutionName("School").organizationBrandName("Literacy").organizationGroupName("Children")
                        .organizationIndustry("Mining / Oil / Gas").participantCategory("pelajar")
                        .mobilePhone("+62 812-3456 / 0856 7890").build(),
                Database.builder().id(5L).databaseDestination(DatabaseDestination.PARTICIPANT).firstName("Ali")
                        .mobilePhone("000000").build(),
                Database.builder().id(6L).databaseDestination(DatabaseDestination.PARTICIPANT).firstName("Zara")
                        .emails(List.of(personal)).build(),
                Database.builder().id(7L).databaseDestination(DatabaseDestination.BOTH).firstName("Hidden").build(),
                Database.builder().id(8L).company(a).isActive(false).firstName("Inactive").build(),
                Database.builder().id(9L).company(b).firstName("Confirmed").build());
        for (Database d : contacts) {
            jdbc.update("""
                    insert into databases (id, database_destination, is_active, company_id, branch_id, salutation,
                      first_name, last_name, position_level, job_title, speciality_division, mobile_phone,
                      normalized_phone, source, institution_name, participant_category, organization_group_name,
                      organization_brand_name, organization_industry)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, d.getId(), d.getDatabaseDestination() == null ? null : d.getDatabaseDestination().name(),
                    d.getIsActive(), d.getCompany() == null ? null : d.getCompany().getId(),
                    d.getBranch() == null ? null : d.getBranch().getId(), d.getSalutation(), d.getFirstName(),
                    d.getLastName(), d.getPositionLevel() == null ? null : d.getPositionLevel().getValue(),
                    d.getJobTitle(), d.getSpecialityDivision(), d.getMobilePhone(), d.getNormalizedPhone(),
                    d.getSource() == null ? null : d.getSource().name(), d.getInstitutionName(), d.getParticipantCategory(),
                    d.getOrganizationGroupName(), d.getOrganizationBrandName(), d.getOrganizationIndustry());
            if (d.getEmails() != null) for (DatabaseEmail e : d.getEmails()) {
                jdbc.update("insert into database_emails(database_id, email, email_type, is_corporate) values (?, ?, ?, ?)",
                        d.getId(), e.getEmail(), e.getEmailType(), e.getIsCorporate());
            }
        }
        jdbc.update("insert into flagged_identities(database_id, status) values (1, 'suspected'), (9, 'confirmed')");
        return contacts;
    }

    private Company company(long id, Group group, String industry, String city) {
        var c = Company.builder().id(id).group(group).name("Company " + id).brandName("Brand " + id)
                .industry(industry).website("example.test").city(city).address("Main Street").officePhone("555").build();
        jdbc.update("insert into companies values (?, ?, ?, ?, ?, ?, ?, ?, ?)", c.getId(), group.getId(),
                c.getName(), c.getBrandName(), industry, c.getWebsite(), city, c.getAddress(), c.getOfficePhone());
        return c;
    }

    private record Filter(String search, Long group, Long company, Long branch, String position, String industry,
                          String city, String tab, String destination) {
        ResponseEntity<?> list(DatabaseController controller, String sort, String order, int page, int size, String auth) {
            return controller.getDatabasesList(search, group, company, branch, position, industry, city, tab,
                    sort, order, page, size, destination, auth);
        }
        ResponseEntity<?> options(DatabaseController controller, String auth) {
            return controller.getDatabaseFilterOptions(search, group, company, branch, position, industry, city,
                    tab, destination, auth);
        }
    }

    private static final Filter ALL = new Filter(null, null, null, null, null, null, null, "all", "all");

    private void compare(ResponseEntity<?> expected, ResponseEntity<?> actual, String label) throws Exception {
        assertEquals(200, actual.getStatusCode().value(), label);
        assertEquals(json.readTree(json.writeValueAsBytes(expected.getBody())),
                json.readTree(json.writeValueAsBytes(actual.getBody())), label);
    }

    @Test void filtersAndAnalyticsMatchTheReference() throws Exception {
        for (Filter f : List.of(ALL,
                new Filter("ANA central work@ 628123", null, null, null, null, null, null, "all", "company"),
                new Filter("100%", null, null, null, null, null, null, "all", "all"),
                new Filter("ana", 20L, 41L, 60L, "manajerial/head", "Manufacturing", "Jakarta Barat", "clean", "company"),
                new Filter(null, null, null, null, null, "Financial Service", "Bogor", "dirty", "company"),
                new Filter(null, null, null, null, null, "Telecommunication", null, "all", "all"),
                new Filter("school LITERACY", null, null, null, null, null, null, "clean", "participant"),
                new Filter(null, null, null, null, null, null, null, "dirty", "participant"),
                new Filter("unmatched", null, null, null, null, null, null, "all", "company"))) {
            compare(f.list(reference, "id", "asc", 1, 10, "test"), f.list(postgres, "id", "asc", 1, 10, "test"), f.toString());
            compare(f.options(reference, "test"), f.options(postgres, "test"), f.toString());
        }
        verify(pages, never()).findVisibleSearchRows();
        verify(pages, never()).findAllWithSearchDetails();
    }

    @Test void sortingPaginationAndTiesMatchTheReference() throws Exception {
        for (String sort : List.of("id", "firstName", "lastName", "companyName", "groupName", "brandName",
                "jobTitle", "position", "industry", "city")) {
            compare(ALL.list(reference, sort, "desc", 2, 2, "test"),
                    ALL.list(postgres, sort, "desc", 2, 2, "test"), sort);
        }
        compare(ALL.list(reference, "id", "asc", Integer.MAX_VALUE, 500, "test"),
                ALL.list(postgres, "id", "asc", Integer.MAX_VALUE, 500, "test"), "empty page");
    }

    @Test void onlyRequestedPageDetailsAreHydratedAndFacetsNeedNoEntities() throws Exception {
        compare(ALL.options(reference, "test"), ALL.options(postgres, "test"), "facets");
        verifyNoInteractions(pages);
        compare(ALL.list(reference, "id", "desc", 2, 2, "test"), ALL.list(postgres, "id", "desc", 2, 2, "test"), "page");
        verify(pages).findSearchDetailsByIdIn(List.of(4L, 3L));
        verifyNoMoreInteractions(pages);
    }

    @Test void anonymousRequestsStopBeforeContactReads() {
        var reads = mock(JdbcTemplate.class);
        ReflectionTestUtils.setField(postgres, "postgresSearch", new PostgresContactSearch(reads));
        clearInvocations(reads);
        assertEquals(401, ALL.list(postgres, "id", "asc", 1, 10, null).getStatusCode().value());
        assertEquals(401, ALL.options(postgres, null).getStatusCode().value());
        verifyNoInteractions(reads, pages);
    }
}
