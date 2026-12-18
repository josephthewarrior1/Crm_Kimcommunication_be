package com.crm.controller;

import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.sql.init.mode=never"
})
@Import(ExcelContactReader.class)
class EventImportWorkbookTest {
    @Autowired TestEntityManager entities;
    @Autowired ExcelContactReader reader;
    @Autowired DatabaseRepository contacts;
    @Autowired DatabaseEmailRepository emails;
    @Autowired EventRepository events;
    @Autowired EventParticipantRepository participants;
    @Autowired CompanyRepository companies;
    @Autowired GroupRepository groups;

    private EventController controller() {
        var controller = new EventController();
        var security = mock(SecurityHelper.class);
        var admin = AppUser.builder().id(7L).build();
        when(security.getAuthenticatedUser("test")).thenReturn(admin);
        when(security.hasAnyRole(admin, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        when(security.hasRole(admin, Role.ADMIN)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "eventRepository", events);
        ReflectionTestUtils.setField(controller, "eventParticipantRepository", participants);
        ReflectionTestUtils.setField(controller, "excelContacts", reader);
        ReflectionTestUtils.setField(controller, "databaseRepository", contacts);
        ReflectionTestUtils.setField(controller, "databaseEmailRepository", emails);
        ReflectionTestUtils.setField(controller, "companyRepository", companies);
        ReflectionTestUtils.setField(controller, "groupRepository", groups);
        ReflectionTestUtils.setField(controller, "auditLogService", mock(AuditLogService.class));
        return controller;
    }

    @Test void alreadyRegisteredRowsAreReportedAndDoNotOverwriteProfiles() throws Exception {
        var controller = controller();
        var eventId = entities.persist(Event.builder().name("Repeat request")
                .syncDestination(DatabaseDestination.COMPANY).build()).getId();
        for (int run = 1; run <= 2; run++) {
            MockMultipartFile workbook;
            try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
                var sheet = book.createSheet("Participants");
                var header = sheet.createRow(0);
                header.createCell(0).setCellValue("First Name");
                header.createCell(1).setCellValue("Company Email Address");
                header.createCell(2).setCellValue("Mobile Phone");
                header.createCell(3).setCellValue("Job Title");
                header.createCell(4).setCellValue("Last Name");
                var byEmail = sheet.createRow(1);
                byEmail.createCell(0).setCellValue("Alya");
                byEmail.createCell(1).setCellValue("alya@example.org");
                var byPhone = sheet.createRow(2);
                byPhone.createCell(0).setCellValue("Bima");
                byPhone.createCell(2).setCellValue(run == 1 ? "081234567891" : "+6281234567891");
                for (var row : java.util.List.of(byEmail, byPhone)) {
                    row.createCell(3).setCellValue(run == 1 ? "Analyst" : "Lead");
                }
                book.write(out);
                workbook = new MockMultipartFile("file", "retry.xlsx", "application/octet-stream", out.toByteArray());
            }
            var preview = controller.validateEventParticipantsImport(eventId, workbook, "request", "company", "test");
            assertThat(preview.getStatusCode().value()).isEqualTo(200);
            var summary = (Map<?, ?>) ((Map<?, ?>) preview.getBody()).get("summary");
            assertThat(summary.get("validCount")).isEqualTo(run == 1 ? 2 : 0);
            assertThat(summary.get("duplicateCount")).isEqualTo(run == 1 ? 0 : 2);
            assertThat(participants.count()).isEqualTo(run == 1 ? 0 : 2);
            var saved = controller.importEventParticipants(eventId, workbook, "request", "company", "test");
            assertThat(saved.getStatusCode().value()).as("%s", saved.getBody()).isEqualTo(200);
            assertThat(((Map<?, ?>) saved.getBody()).get("addedParticipants")).isEqualTo(run == 1 ? 2 : 0);
            entities.flush();
            entities.clear();
            assertThat(participants.count()).isEqualTo(2);
            assertThat(((Map<?, ?>) saved.getBody()).get("skippedParticipants")).isEqualTo(run == 1 ? 0 : 2);
            assertThat(contacts.findAll()).hasSize(2).allSatisfy(contact -> {
                assertThat(contact.getDatabaseDestination()).isEqualTo(DatabaseDestination.COMPANY);
                assertThat(contact.getJobTitle()).isEqualTo("Analyst");
            });
        }
    }

    private MockMultipartFile file(Workbook book, String filename, int count) throws Exception {
        try (book; var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Participants");
            var header = sheet.createRow(0);
            // Reordered columns must resolve through the same aliases on both passes.
            header.createCell(0).setCellValue("Email");
            header.createCell(1).setCellValue("Nama Depan");
            header.createCell(2).setCellValue("Mobile Phone");
            for (int i = 1; i <= count; i++) {
                var row = sheet.createRow(i);
                row.createCell(0).setCellValue("person" + i + "@example.org");
                row.createCell(1).setCellValue("Person " + i);
                row.createCell(2).setCellValue("08120000" + (1000 + i));
            }
            book.write(out);
            return new MockMultipartFile("file", filename, "application/octet-stream", out.toByteArray());
        }
    }

    @Test void largeDirectoryOnlyLoadsMatchingContactsAndRetryDoesNotDuplicate() throws Exception {
        var controller = controller();
        var em = entities.getEntityManager();
        em.createNativeQuery("""
                insert into databases (id, database_destination, first_name, mobile_phone, is_active, created_at, updated_at)
                select -x, 'COMPANY', concat('Other ', x), concat('08770000', x), true,
                       current_timestamp, current_timestamp from system_range(1, 12106)
                """).executeUpdate();
        em.createNativeQuery("""
                insert into database_emails (database_id, email, is_primary, is_verified, is_corporate, created_at)
                select -x, concat('other', x, '@example.org'), true, true, true, current_timestamp from system_range(1, 12106)
                """).executeUpdate();
        var owner = entities.persist(com.crm.domain.Database.builder().firstName("Person 1").build());
        entities.persist(DatabaseEmail.builder().database(owner).email("primary@example.org").build());
        entities.persist(DatabaseEmail.builder().database(owner).email("person1@example.org").build());
        var eventId = entities.persist(Event.builder().name("Synthetic event").syncDestination(DatabaseDestination.COMPANY).build()).getId();
        entities.flush();
        entities.clear();
        var file = file(new XSSFWorkbook(), "participants.xlsx", 250);
        var statistics = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean previous = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            long queries = statistics.getPrepareStatementCount();
            long start = System.nanoTime();
            var preview = controller.validateEventParticipantsImport(eventId, file, "request", "company", "test");
            long used = statistics.getPrepareStatementCount() - queries;
            System.out.printf("Synthetic 12107 contacts, 250 Excel rows: preview %d ms, %d statements%n",
                    (System.nanoTime() - start) / 1_000_000, used);
            assertThat(preview.getStatusCode().value()).as("%s", preview.getBody()).isEqualTo(200);
            assertThat(used).isLessThanOrEqualTo(6);
            assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isLessThan(12);
            assertThat(participants.findImportLinks(eventId)).isEmpty();
            assertThat(contacts.count()).isEqualTo(12107);
        } finally {
            statistics.setStatisticsEnabled(previous);
        }
        entities.clear();
        for (int run = 1; run <= 2; run++) {
            long start = System.nanoTime();
            var saved = controller.importEventParticipants(eventId, file, "request", "company", "test");
            entities.flush();
            entities.clear();
            System.out.printf("Synthetic save %d: %d ms%n", run, (System.nanoTime() - start) / 1_000_000);
            assertThat(saved.getStatusCode().value()).as("%s", saved.getBody()).isEqualTo(200);
            assertThat(((Map<?, ?>) saved.getBody()).get("addedParticipants")).isEqualTo(run == 1 ? 250 : 0);
            assertThat(participants.findImportLinks(eventId)).hasSize(250)
                    .anyMatch(link -> link.getDatabaseId().equals(owner.getId()));
            assertThat(contacts.count()).isEqualTo(12107 + 249);
        }
    }

    @Test void oldExcelFormatCanBePreviewedAndSaved() throws Exception {
        var controller = controller();
        var eventId = entities.persist(Event.builder().name("Legacy format").syncDestination(DatabaseDestination.PARTICIPANT).build()).getId();
        var file = file(new HSSFWorkbook(), "participants.xls", 1);
        var preview = controller.validateEventParticipantsImport(eventId, file, "pre_event", "participant", "test");
        assertThat(preview.getStatusCode().value()).isEqualTo(200);
        assertThat(participants.findImportLinks(eventId)).isEmpty();
        var saved = controller.importEventParticipants(eventId, file, "pre_event", "participant", "test");
        assertThat(saved.getStatusCode().value()).isEqualTo(200);
        assertThat(participants.findImportLinks(eventId)).hasSize(1);
    }
}
