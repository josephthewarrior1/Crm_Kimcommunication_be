package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.Event;
import com.crm.domain.Role;
import com.crm.repository.CompanyRepository;
import com.crm.repository.DatabaseEmailRepository;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import com.crm.repository.EventRepository;
import com.crm.repository.GroupRepository;
import com.crm.repository.PostgresContactSearch;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import jakarta.persistence.EntityManager;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Synthetic rows only. Shares the disposable local database setup of ContactScalePostgresTest. */
@DataJpaTest(showSql = false, properties = {
        "spring.datasource.url=${CRM_SCALE_TEST_URL}", "spring.datasource.username=${CRM_TEST_PG_USER}",
        "spring.datasource.password=${CRM_TEST_PG_PASSWORD}", "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.jpa.hibernate.ddl-auto=none", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.liquibase.enabled=true", "spring.sql.init.mode=never"
})
@Import(ExcelContactReader.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRM_SCALE_TEST_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/crm_scale_test")
class EventPartialImportPostgresTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired ExcelContactReader reader;
    @Autowired DatabaseRepository contacts;
    @Autowired DatabaseEmailRepository emails;
    @Autowired EventRepository events;
    @Autowired EventParticipantRepository participants;
    @Autowired CompanyRepository companies;
    @Autowired GroupRepository groups;

    @Test void mixedWorkbookAddsOnlyEligibleRowsAndRetryChangesNothing() throws Exception {
        assertEquals("crm_scale_test", jdbc.queryForObject("select current_database()", String.class));
        assertEquals(0, contacts.count());
        var admin = AppUser.builder().username("qa-import").email("qa-import@example.invalid").password("unused").build();
        em.persist(admin);
        var event = events.save(Event.builder().name("Synthetic mixed workbook").syncDestination(DatabaseDestination.COMPANY).build());
        em.flush();
        jdbc.execute("""
            insert into databases (id,database_destination,first_name,last_name,mobile_phone,is_active,created_at,updated_at)
                select 50000+n,'COMPANY',(case when n<=121 then 'Example ' else 'Archive ' end)||n,
                       'Test','0812'||(10000000+n),true,now(),now() from generate_series(1,12107) n;
            insert into database_emails (database_id,database_destination,email,email_type,is_corporate,is_primary,is_verified,created_at)
                select 50000+n,'COMPANY','user'||n||'@example.invalid','company',true,true,true,now() from generate_series(1,121) n;
            """);
        var controller = new EventController();
        var guard = mock(SecurityHelper.class);
        when(guard.getAuthenticatedUser("fixture")).thenReturn(admin);
        when(guard.hasAnyRole(admin, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        when(guard.hasRole(admin, Role.ADMIN)).thenReturn(true);
        ReflectionTestUtils.setField(controller,"securityHelper",guard);
        ReflectionTestUtils.setField(controller,"eventRepository",events);
        ReflectionTestUtils.setField(controller,"eventParticipantRepository",participants);
        ReflectionTestUtils.setField(controller,"excelContacts",reader);
        ReflectionTestUtils.setField(controller,"entityManager",em);
        ReflectionTestUtils.setField(controller,"databaseRepository",contacts);
        ReflectionTestUtils.setField(controller,"databaseEmailRepository",emails);
        ReflectionTestUtils.setField(controller,"companyRepository",companies);
        ReflectionTestUtils.setField(controller,"groupRepository",groups);
        var audit = mock(AuditLogService.class);
        ReflectionTestUtils.setField(controller,"auditLogService",audit);
        MockMultipartFile file = syntheticWorkbook();
        var initialMode = em.getFlushMode();
        long started = System.nanoTime();
        var preview = (Map<?, ?>) controller.validateEventParticipantsImport(event.getId(), file,"request","company","fixture").getBody();
        var summary = (Map<?, ?>) preview.get("summary");
        assertEquals(919,summary.get("validCount"));
        assertEquals(91,summary.get("errorCount"));
        assertEquals(1,summary.get("duplicateCount"));
        assertEquals(0,participants.count());
        assertEquals(12107,contacts.count());
        long checked = System.nanoTime();
        var saved = controller.importEventParticipants(event.getId(),file,"request","company","fixture",(String)preview.get("previewKey"));
        assertEquals(initialMode, em.getFlushMode());
        em.flush();
        long finished = System.nanoTime();
        System.out.printf("Synthetic partial PostgreSQL, 1011 rows: preview %d ms, save %d ms%n",
                (checked-started)/1_000_000,(finished-checked)/1_000_000);
        assertEquals(200,saved.getStatusCode().value());
        var result = (Map<?,?>)saved.getBody();
        assertEquals(798,result.get("createdContacts"));
        assertEquals(121,result.get("updatedContacts"));
        assertEquals(92,((List<?>)result.get("skippedRows")).size());
        assertEquals(919,participants.count());
        assertEquals(12107+798,contacts.count());
        var dirty = new PostgresContactSearch.Criteria("Example", null, null, null, null, null, null, "dirty", "company");
        assertEquals(919, new PostgresContactSearch(jdbc).page(dirty,"id","asc",10,0).total(),
                "The real CRM Data Kotor filter must include every incomplete synthetic profile");
        assertEquals(80,companies.count(), "Already used company names must not create duplicates");
        assertEquals("081210000001",jdbc.queryForObject("select mobile_phone from databases where id=50001",String.class));
        assertEquals(0,jdbc.queryForObject("select count(*) from companies where name='Rejected'",Integer.class));
        assertEquals(1,jdbc.queryForObject("select count(*) from databases where first_name='Example 122' and mobile_phone is null and entry_method='excel_import'",Integer.class));
        em.clear();
        var repeat = controller.importEventParticipants(event.getId(),file,"request","company","fixture",(String)preview.get("previewKey"));
        assertEquals(409, repeat.getStatusCode().value());
        assertEquals(919,participants.count());
        assertEquals(12107+798,contacts.count());
        var rechecked = (Map<?, ?>)controller.validateEventParticipantsImport(event.getId(),file,"request","company","fixture").getBody();
        var nextSummary = (Map<?, ?>) rechecked.get("summary");
        assertEquals(0, nextSummary.get("validCount"));
        assertEquals(920, nextSummary.get("duplicateCount"));
        assertEquals(91, nextSummary.get("errorCount"));
        verify(audit).recordUserAction(eq(admin), eq("EVENT_PARTICIPANT"), eq("IMPORT_EXCEL"), eq(event.getId()), anyString(), anyString());
    }

    private MockMultipartFile syntheticWorkbook() throws Exception {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Example");
            var headings = sheet.createRow(0);
            String[] headers={"First Name","Last Name","Company Email Address","Mobile Phone","Company Name","Job Title"};
            for(int k=0;k<headers.length;k++) headings.createCell(k).setCellValue(headers[k]);
            for(int i=1;i<=1011;i++) {
                int n = i==920 ? 1 : i;
                var row = sheet.createRow(i);
                row.createCell(0).setCellValue("Example "+n);
                row.createCell(1).setCellValue("Test");
                row.createCell(2).setCellValue(n<=991 ? "user"+n+"@example.invalid" : "");
                row.createCell(3).setCellValue(n>991 ? "" : n>920 ? "081210012107"
                        : n==1 || n==122 ? "(+62) 6281198899666" : (n<=121?"0812":"0815")+(10000000+n));
                row.createCell(4).setCellValue(n<=919 ? "Example PT "+n%80 : "Rejected");
                row.createCell(5).setCellValue("Analyst");
            }
            book.write(out);
            return new MockMultipartFile("file","synthetic.xlsx","application/octet-stream",out.toByteArray());
        }
    }
}
