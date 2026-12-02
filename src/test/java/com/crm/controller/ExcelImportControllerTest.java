package com.crm.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExcelImportControllerTest {
    private ExcelImportController controller;
    private DatabaseRepository databases;
    private DatabaseEmailRepository emails;
    private CompanyRepository companies;
    private CompanyBranchRepository branches;
    private List<CompanyBranch> storedBranches;
    private GroupRepository groups;
    private final Company company = Company.builder().id(10L).name("Example PT").address("Alamat lama").build();

    @BeforeEach
    void setup() {
        controller = new ExcelImportController();
        databases = mock(DatabaseRepository.class);
        when(databases.tryLockImportDestination(anyInt())).thenReturn(true);
        when(databases.findForExcelImport(any(DatabaseDestination.class))).thenAnswer(call -> databases.findAll());
        emails = mock(DatabaseEmailRepository.class);
        companies = mock(CompanyRepository.class);
        branches = mock(CompanyBranchRepository.class);
        storedBranches = new ArrayList<>();
        groups = mock(GroupRepository.class);
        SecurityHelper security = mock(SecurityHelper.class);
        AppUser user = AppUser.builder().id(1L).build();
        when(security.getAuthenticatedUser("test")).thenReturn(user);
        when(security.hasAnyRole(user, Role.ADMIN, Role.MANAGER)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "databaseRepository", databases);
        ReflectionTestUtils.setField(controller, "databaseEmailRepository", emails);
        ReflectionTestUtils.setField(controller, "companyRepository", companies);
        ReflectionTestUtils.setField(controller, "companyBranchRepository", branches);
        ReflectionTestUtils.setField(controller, "groupRepository", groups);
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "auditLogService", mock(AuditLogService.class));
        ReflectionTestUtils.setField(controller, "suspiciousIdentityService", mock(SuspiciousIdentityService.class));
        when(companies.findAll()).thenReturn(new ArrayList<>(List.of(company)));
        when(branches.findAll()).thenAnswer(invocation -> new ArrayList<>(storedBranches));
        when(branches.save(any())).thenAnswer(invocation -> {
            CompanyBranch branch = invocation.getArgument(0);
            if (branch.getId() == null) {
                branch.setId(1000L + storedBranches.size());
                storedBranches.add(branch);
            }
            return branch;
        });
        when(companies.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(groups.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(emails.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(databases.save(any())).thenAnswer(invocation -> {
            Database contact = invocation.getArgument(0);
            if (contact.getId() == null) contact.setId(100L);
            return contact;
        });
    }

    @Test
    void personalEmailColumnOnlyAcceptsPublicPersonalDomains() {
        assertEquals(List.of(), ExcelImportController.getCorporateEmailsInPersonalColumn("person@gmail.com; other@yahoo.co.id"));
        assertEquals(List.of("person@company.co.id"), ExcelImportController.getCorporateEmailsInPersonalColumn("person@company.co.id"));
        assertEquals(List.of("staff@company.com"), ExcelImportController.getCorporateEmailsInPersonalColumn("owner@outlook.com, staff@company.com"));
    }

    @Test
    void importsOnlySixtyCleanRowsOutOfOneHundredAndReportsOriginalRowNumbers() throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            String[] data = row("Person" + i, "08123456" + String.format("%04d", i), "office@example.com", "");
            if (i >= 60) {
                data[9] = "";
                data[1] = "Skipped Holding";
                data[3] = "Skipped Company PT";
            }
            rows.add(data);
        }
        var upload = file(rows.toArray(String[][]::new));
        assertEquals(60, preview(upload).getNewCount());
        assertEquals(40, preview(upload).getIncompleteCount());
        var response = controller.importDatabases(upload, "company", "test");
        assertEquals(200, response.getStatusCode().value());
        var body = (java.util.Map<?, ?>) response.getBody();
        assertEquals(100, body.get("totalRows"));
        assertEquals(60, body.get("count"));
        assertEquals(60, body.get("newCount"));
        assertEquals(0, body.get("updatedCount"));
        assertEquals(40, body.get("skippedCount"));
        var skipped = (List<ExcelImportController.RowPreview>) body.get("skippedRows");
        assertEquals(62, skipped.get(0).getRowNum());
        assertEquals(101, skipped.get(39).getRowNum());
        assertTrue(skipped.stream().allMatch(r -> r.getMessage().contains("Job Title")));
        verify(databases, times(60)).save(any());
        verify(databases, never()).save(argThat(d -> Integer.parseInt(d.getFirstName().substring(6)) >= 60));
        verify(companies, never()).save(argThat(c -> "Skipped Company PT".equals(c.getName())));
        verify(groups, never()).save(argThat(g -> "Skipped Holding".equals(g.getName())));
    }

    @Test
    void conflictedCompanySkipsEveryRowIncludingLaterMatchingRowsButOtherCompanyImports() throws Exception {
        String[] first = row("First", "081234567891", "office@example.com", "");
        String[] second = row("Second", "081234567892", "office@example.com", "");
        String[] third = row("Third", "081234567893", "office@example.com", "");
        second[15] = "Manufacturing";
        String[] clean = row("Clean", "081234567894", "office@example.com", "");
        clean[3] = "Other Company PT";
        var upload = file(first, second, third, clean);
        assertEquals(3, preview(upload).getConflictCount());
        var body = (java.util.Map<?, ?>) controller.importDatabases(upload, "company", "test").getBody();
        assertEquals(1, body.get("newCount"));
        assertEquals(3, body.get("skippedCount"));
        verify(databases).save(argThat(d -> "Clean".equals(d.getFirstName())));
        verify(companies, never()).save(company);
    }

    @Test
    void personalDuplicatesAreBothSkippedWithoutBlockingAnIndependentCleanRow() throws Exception {
        var upload = file(row("First", "081234567890", "office@example.com", "same@gmail.com"),
                row("Second", "081234567890", "office@example.com", "same@gmail.com"),
                row("Clean", "081234567891", "office@example.com", ""));
        var body = (java.util.Map<?, ?>) controller.importDatabases(upload, "company", "test").getBody();
        assertEquals(1, body.get("count"));
        assertEquals(2, body.get("skippedCount"));
        verify(databases).save(argThat(d -> "Clean".equals(d.getFirstName())));
        verify(emails, never()).save(argThat(e -> "same@gmail.com".equals(e.getEmail())));
    }

    @Test
    void blankUpdateNeedsRealRetainedDataAndCleanUpdatesAreCountedSeparately() throws Exception {
        Database existing = contact(1L, "Andi", "Person", "081234567890");
        when(databases.findAll()).thenReturn(List.of(existing));
        when(databases.findById(1L)).thenReturn(Optional.of(existing));
        String[] update = row("Andi", "", "office@example.com", "");
        update[9] = "";
        assertEquals(1, preview(file(update)).getIncompleteCount());
        existing.setJobTitle("Existing Job");
        assertEquals(1, preview(file(update)).getDuplicateCount());
        update[20] = "";
        assertEquals(1, preview(file(update)).getIncompleteCount());
        company.setCity("Jakarta");
        String[] dirty = row("Dirty", "081234567892", "office@example.com", "bad-email");
        var body = (java.util.Map<?, ?>) controller.importDatabases(file(update,
                row("New", "081234567891", "office@example.com", ""), dirty), "company", "test").getBody();
        assertEquals(2, body.get("count"));
        assertEquals(1, body.get("newCount"));
        assertEquals(1, body.get("updatedCount"));
        assertEquals(1, body.get("skippedCount"));
        assertEquals("Existing Job", existing.getJobTitle());
        assertEquals("081234567890", existing.getMobilePhone());
    }

    @Test
    void revalidatesAtImportAndAllDirtyFilesHaveNoWrites() throws Exception {
        var upload = file(row("Clean", "081234567890", "office@example.com", ""));
        assertEquals(1, preview(upload).getNewCount());
        when(databases.findAll()).thenReturn(List.of(contact(1L, "Other", "Person", "081234567890")));
        var response = controller.importDatabases(upload, "company", "test");
        assertEquals(400, response.getStatusCode().value());
        var body = (java.util.Map<?, ?>) response.getBody();
        assertEquals(0, body.get("count"));
        assertEquals(1, body.get("skippedCount"));
        verify(databases, never()).save(any());
        verify(companies, never()).save(any());
        verify(groups, never()).save(any());
        verify(emails, never()).save(any());
    }

    @Test
    void companyDestinationStillRequiresInstitutionalEmailForPublicEmailOnlyUpdate() throws Exception {
        Database existing = contact(1L, "Andi", "Person", "081234567890");
        existing.getEmails().add(email(existing, "andi@gmail.com", true, true));
        when(databases.findAll()).thenReturn(List.of(existing));
        when(databases.findById(1L)).thenReturn(Optional.of(existing));
        var upload = file(row("Andi", "081234567890", "", "andi@gmail.com"));
        var result = preview(upload);
        assertEquals(1, result.getIncompleteCount());
        assertEquals(0, result.getDuplicateCount());
        assertEquals(400, controller.importDatabases(upload, "company", "test").getStatusCode().value());
        assertTrue(existing.getEmails().get(0).getIsCorporate(), "Rejected company import preserves stored data");
    }

    @Test
    void onlyNewImportedContactsGetUploadAttribution() throws Exception {
        assertEquals(200, controller.importDatabases(file(row("New", "081234567899", "office@example.com", "")), "company", "test").getStatusCode().value());
        verify(databases).save(argThat(saved -> "New".equals(saved.getFirstName())
                && Long.valueOf(1L).equals(saved.getCreatedByUserId()) && "excel_import".equals(saved.getEntryMethod())));
        clearInvocations(databases);
        Database existing = contact(1L, "Andi", "Person", "081234567890");
        existing.setCreatedByUserId(9L);
        existing.setEntryMethod("manual");
        when(databases.findAll()).thenReturn(List.of(existing));
        when(databases.findById(1L)).thenReturn(Optional.of(existing));
        assertEquals(200, controller.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test").getStatusCode().value());
        assertEquals(9L, existing.getCreatedByUserId());
        assertEquals("manual", existing.getEntryMethod());
        // Legacy contacts remain unattributed even when imported again.
        existing.setCreatedByUserId(null); existing.setEntryMethod(null);
        assertEquals(200, controller.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test").getStatusCode().value());
        assertNull(existing.getCreatedByUserId());assertNull(existing.getEntryMethod());
    }

    @Test
    void sharedInstitutionalCompanyEmailAndOfficePhoneAreAllowed() throws Exception {
        for (String shared : List.of("sales@example.com", "support@campus.ac.id")) {
            String[] a = row("Andi", "081234567890", shared, "andi@gmail.com");
            String[] b = row("Budi", "081234567891", shared, "budi@gmail.com");
            var preview = preview(file(a, b));
            assertEquals(2, preview.getNewCount());
            assertEquals(0, preview.getConflictCount());
        }
    }

    @Test
    void officePhoneFormattingDoesNotBlockPreviewOrImport() throws Exception {
        for (String equivalent : List.of("(022) 6030798", "+62 22 6030798", "62226030798", "022-6030798", "022.6030798")) {
            String[] a = row("Andi", "081234567890", "office@example.com", "");
            String[] b = row("Budi", "081234567891", "office@example.com", "");
            a[11] = "22 6030798";
            b[11] = equivalent;
            var upload = file(a, b);
            assertEquals(0, preview(upload).getConflictCount(), equivalent);
            assertEquals(200, controller.importDatabases(upload, "company", "test").getStatusCode().value(), equivalent);
        }
        assertEquals("62226030798", company.getOfficePhone());
    }

    @Test
    void importTidiesEquivalentExistingOfficePhoneWithoutReplacingAnotherNumber() throws Exception {
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[11] = "22 6030798";
        for (String existing : List.of("22 6030798", "(022) 6030798", "+62 22 6030798", "62226030798")) {
            company.setOfficePhone(existing);
            assertEquals(200, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
            assertEquals("62226030798", company.getOfficePhone());
        }
        company.setOfficePhone("(021) 123456");
        assertEquals(200, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        assertEquals("(021) 123456", company.getOfficePhone());
    }

    @Test
    void newCompanyStoresCanonicalOfficePhone() throws Exception {
        when(companies.findAll()).thenReturn(new ArrayList<>());
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[11] = "22 6030798";
        assertEquals(200, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        verify(companies).save(argThat(saved -> "62226030798".equals(saved.getOfficePhone())));
    }

    @Test
    void officePhoneNormalizationStillRejectsDifferentNumbersAndIndustry() throws Exception {
        String[] a = row("Andi", "081234567890", "office@example.com", "");
        String[] b = row("Budi", "081234567891", "office@example.com", "");
        a[11] = "22 6030798";
        for (String different : List.of("(022) 6030799", "(022) 6030798 ext 12", "022 6030798 / 022 6030799")) {
            b[11] = different;
            var upload = file(a, b);
            assertEquals(2, preview(upload).getConflictCount(), different);
            assertEquals(400, controller.importDatabases(upload, "company", "test").getStatusCode().value(), different);
        }
        b[11] = "(022) 6030798";
        a[15] = "Education - K12";
        b[15] = "Education - Higher";
        var result = preview(file(a, b));
        assertEquals(2, result.getConflictCount());
        assertTrue(result.getRows().get(0).getMessage().contains("Industry"));
        assertFalse(result.getRows().get(0).getMessage().contains("Office Phone"));
        verify(databases, never()).save(any());
    }

    @Test
    void personalEmailAndNormalizedMobileDuplicatesBlockPreviewAndImport() throws Exception {
        var file = file(row("Andi", "081234567890", "office@example.com", "same@gmail.com"),
                row("Budi", "+62 812-3456-7890", "office@example.com", "SAME@gmail.com"));
        var preview = preview(file);
        assertEquals(2, preview.getConflictCount());
        assertTrue(preview.getRows().get(0).getMessage().contains("Mobile Phone"));
        assertTrue(preview.getRows().get(0).getMessage().contains("Personal Email"));
        assertEquals(400, controller.importDatabases(file, "company", "test").getStatusCode().value());
        verify(databases, never()).save(any());
        verify(companies, never()).save(any());
        verify(groups, never()).save(any());
    }

    @Test
    void checksAllPhoneOwnersEvenWhenFirstOwnerIsTheUpdateTarget() throws Exception {
        Database target = contact(1L, "Andi", "Person", "081234567890");
        Database other = contact(2L, "Budi", "Person", "+62 812-3456-7890");
        // Legacy records have no normalized_phone: compare normalized raw numbers too.
        when(databases.findAll()).thenReturn(List.of(target, other));
        var preview = preview(file(row("Andi", "081234567890", "office@example.com", "")));
        assertEquals("CONFLICT", preview.getRows().get(0).getStatus());
        assertTrue(preview.getRows().get(0).getMessage().contains("ID 2"));
    }

    @Test
    void emailCannotBypassPersonalUniquenessThroughCompanyColumn() throws Exception {
        Database owner = contact(1L, "Andi", "Person", "081234567890");
        owner.getEmails().add(email(owner, "owner@gmail.com", false, true));
        when(databases.findAll()).thenReturn(List.of(owner));
        assertEquals(1, preview(file(row("Budi", "081234567891", "owner@gmail.com", ""))).getConflictCount());

        when(databases.findAll()).thenReturn(List.of());
        var preview = preview(file(row("Andi", "081234567890", "office@example.com", "owner@gmail.com"),
                row("Budi", "081234567891", "owner@gmail.com", "")));
        assertEquals(2, preview.getConflictCount());
    }

    @Test
    void malformedEmailsAndCorporatePersonalEmailsAreRejected() throws Exception {
        for (String personal : List.of("not-an-email", "name@@gmail.com", "name@company.com")) {
            assertEquals(1, preview(file(row("Andi", "081234567890", "office@example.com", personal))).getConflictCount());
        }
    }

    @Test
    void splitNamesAndWhitespaceResolveSameContactAndAmbiguityIsRejected() throws Exception {
        Database target = contact(1L, "Andi Person", "Name", "081234567890");
        when(databases.findAll()).thenReturn(List.of(target));
        String[] data = row("  Andi  ", "081234567890", "office@example.com", "");
        data[6] = "Person  Name";
        var preview = preview(file(data));
        assertEquals(1, preview.getDuplicateCount());
        assertEquals(1L, preview.getRows().get(0).getExistingDatabaseId());
        when(databases.findAll()).thenReturn(List.of(target, contact(2L, "Andi", "Person Name", "081234567891")));
        assertEquals(1, preview(file(data)).getConflictCount());
    }

    @Test
    void personalEmailFindsTheContactButCompanyTransferStillRequiresExplicitEdit() throws Exception {
        Database target = contact(1L, "Andi", "Person", "081234567890");
        target.setCompany(Company.builder().name("Previous PT").build());
        target.getEmails().add(email(target, "andi@gmail.com", false, true));
        when(databases.findAll()).thenReturn(List.of(target));
        var held = preview(file(row("Andi", "081234567890", "office@example.com", "andi@gmail.com")));
        assertEquals(1, held.getConflictCount()); assertEquals(1L, held.getRows().get(0).getExistingDatabaseId());
        assertTrue(held.getRows().get(0).getMessage().contains("perusahaan lain"));
        assertEquals(1, preview(file(row("Budi", "081234567891", "office@example.com", "andi@gmail.com"))).getConflictCount());
    }

    @Test
    void repeatingContactOrContradictoryCompanyRowsAreRejected() throws Exception {
        String[] a = row("Andi", "081234567890", "office@example.com", "");
        String[] b = row("Andi", "081234567891", "other@example.com", "");
        assertEquals(2, preview(file(a, b)).getConflictCount());
        b[5] = "Budi";
        b[10] = "Alamat berbeda";
        assertEquals(2, preview(file(a, b)).getConflictCount());
    }

    @Test
    void normalizedCompanyNameReusesMasterAndDoesNotCreateAnUnusedGroup() throws Exception {
        Group existingGroup = Group.builder().id(20L).name("Existing Holding").build();
        company.setGroup(existingGroup);
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[3] = "PT. Example";
        assertEquals(200, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        verify(companies).save(company);
        verify(groups, never()).save(any());
        assertSame(existingGroup, company.getGroup());

        when(companies.findAll()).thenReturn(List.of(company, Company.builder().id(11L).name("PT Example").build()));
        assertEquals(1, preview(file(data)).getConflictCount());
    }

    @Test
    void movingAnEmailToAnotherTypeRepairsTheRemainingPrimary() throws Exception {
        Database target = contact(1L, "Andi", "Person", "081234567890");
        target.getEmails().add(email(target, "office@company.example", false, true));
        target.getEmails().add(email(target, "retained@gmail.com", false, false));
        when(databases.findAll()).thenReturn(List.of(target));
        when(databases.findById(1L)).thenReturn(Optional.of(target));
        assertEquals(200, controller.importDatabases(file(row("Andi", "081234567890", "office@company.example", "")), "company", "test")
                .getStatusCode().value());
        assertEquals(1, target.getEmails().stream().filter(e -> e.getIsCorporate() && e.getIsPrimary()).count());
        assertEquals(1, target.getEmails().stream().filter(e -> !e.getIsCorporate() && e.getIsPrimary()).count());
    }

    @Test
    void mergePreservesOldValuesCompanyAndInactiveStatusAndHasOnePrimaryPerType() throws Exception {
        Database target = contact(1L, "Andi", "Person", "081234567890");
        target.setJobTitle("Manager lama");
        target.setIsActive(false);
        target.getEmails().add(email(target, "old@example.com", true, true));
        target.getEmails().add(email(target, "old@gmail.com", false, true));
        when(databases.findAll()).thenReturn(List.of(target));
        when(databases.findById(1L)).thenReturn(Optional.of(target));
        String[] data = row("Andi", "", "new@example.com; other@example.com", "new@gmail.com");
        data[9] = "";
        var file = file(data);
        assertEquals(1, preview(file).getDuplicateCount());
        assertEquals(200, controller.importDatabases(file, "company", "test").getStatusCode().value());
        assertEquals("Manager lama", target.getJobTitle());
        assertEquals("081234567890", target.getMobilePhone());
        assertFalse(target.getIsActive());
        assertEquals("Alamat lama", company.getAddress());
        assertEquals(5, target.getEmails().size());
        assertEquals(1, target.getEmails().stream().filter(e -> e.getIsCorporate() && e.getIsPrimary()).count());
        assertEquals(1, target.getEmails().stream().filter(e -> !e.getIsCorporate() && e.getIsPrimary()).count());
    }

    @Test
    void blankNamesAreNotSilentlySkippedAndBadHeadersAreRejected() throws Exception {
        String[] data = row("", "081234567890", "office@example.com", "");
        data[6] = "";
        assertEquals(1, preview(file(data)).getIncompleteCount());
        try (Workbook workbook = new XSSFWorkbook()) {
            workbook.createSheet().createRow(0).createCell(0).setCellValue("Wrong header");
            assertEquals(400, controller.previewImport(upload(workbook), "company").getStatusCode().value());
        }
    }

    @Test
    void oldXlsFormatIsSupported() throws Exception {
        try (Workbook workbook = new HSSFWorkbook()) {
            populate(workbook, row("Andi", "081234567890", "office@example.com", ""));
            assertEquals(1, preview(upload(workbook)).getNewCount());
        }
    }

    @Test
    void busyImportReturnsImmediatelyBeforePreviewOrAnyWrite() throws Exception {
        when(databases.tryLockImportDestination(1)).thenReturn(false);
        var result = controller.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test");
        assertEquals(409, result.getStatusCode().value());
        var body = (java.util.Map<?, ?>) result.getBody();
        assertEquals("IMPORT_IN_PROGRESS", body.get("code"));
        verify(databases).tryLockImportDestination(1);
        verify(databases, never()).findForExcelImport(any());
        verify(databases, never()).findAll();
        verify(databases, never()).save(any());
        verifyNoInteractions(emails, companies, branches, groups);
    }

    @Test
    void importLocksTheExplicitDestinationBeforeFreshScopedPreview() throws Exception {
        assertEquals(200, controller.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test").getStatusCode().value());
        var sequence = inOrder(databases);
        sequence.verify(databases).tryLockImportDestination(1);
        sequence.verify(databases).findForExcelImport(DatabaseDestination.COMPANY);
        assertEquals(200, controller.importDatabases(file(row("Student", "081234567891", "student@gmail.com", "")), "participant", "test").getStatusCode().value());
        sequence.verify(databases).tryLockImportDestination(2);
        sequence.verify(databases).findForExcelImport(DatabaseDestination.PARTICIPANT);
        verify(databases, times(1)).tryLockImportDestination(1);
        verify(databases, times(1)).tryLockImportDestination(2);
    }

    @Test
    void invalidDestinationEmptyFileAndUnauthorizedRequestsDoNotAcquireImportLocks() throws Exception {
        var upload = file(row("Andi", "081234567890", "office@example.com", ""));
        assertEquals(400, controller.importDatabases(upload, "both", "test").getStatusCode().value());
        assertEquals(400, controller.importDatabases(new MockMultipartFile("file", new byte[0]), "company", "test").getStatusCode().value());
        assertEquals(401, controller.importDatabases(upload, "company", "unknown").getStatusCode().value());
        verify(databases, never()).tryLockImportDestination(anyInt());
        verify(databases, never()).findForExcelImport(any());
    }

    @Test
    void importRetainsAffiliationForThePreviouslyStoredInstitutionName() throws Exception {
        Database existing = Database.builder().id(1L).firstName("Andi").lastName("Person").mobilePhone("081234567890")
                .databaseDestination(DatabaseDestination.PARTICIPANT).institutionCompanyId(10L)
                .institutionName("Official Campus").institutionImportNames(new String[]{"Previous Campus Name"})
                .emails(new ArrayList<>()).build();
        when(databases.findAll()).thenReturn(List.of(existing));
        when(databases.findById(1L)).thenReturn(Optional.of(existing));
        String[] update = row("Andi", "081234567890", "", "");
        update[3] = "Previous Campus Name";
        var result = controller.importDatabases(file(update), "participant", "test");
        assertEquals(200, result.getStatusCode().value());
        assertEquals(1, ((java.util.Map<?, ?>) result.getBody()).get("updatedCount"));
        assertEquals(10L, existing.getInstitutionCompanyId());
        assertEquals("Official Campus", existing.getInstitutionName());

        update[3] = "Different Campus";
        var preview = controller.previewImport(file(update), "participant");
        assertEquals(1, ((ExcelImportController.ImportPreviewResponse) preview.getBody()).getConflictCount());
        verify(databases).save(existing);
    }

    @Test
    void concurrentWriterUniqueConflictRollsBackOnlyThisRequestWithoutReturningSqlDetails() throws Exception {
        RecordingTransactionManager manager = new RecordingTransactionManager();
        ProxyFactory factory = new ProxyFactory(controller);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        ExcelImportController proxy = (ExcelImportController) factory.getProxy();
        doThrow(new org.springframework.dao.DataIntegrityViolationException(
                "insert into database_emails private@example.invalid", new java.sql.SQLException("private unique detail", "23505")))
                .when(databases).save(any());

        var result = proxy.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test");

        assertEquals(409, result.getStatusCode().value());
        var body = (java.util.Map<?, ?>) result.getBody();
        assertEquals("IMPORT_DATA_CHANGED", body.get("code"));
        assertTrue(body.get("message").toString().contains("permintaan ini"));
        assertFalse(body.toString().contains("private"));
        assertFalse(body.toString().contains("23505"));
        assertFalse(body.containsKey("error"));
        assertTrue(manager.rolledBack);
        assertFalse(manager.committed);
    }

    @Test
    void deferredUniqueConstraintIsFlushedInsideTheRollbackHandler() throws Exception {
        RecordingTransactionManager manager = new RecordingTransactionManager();
        ProxyFactory factory = new ProxyFactory(controller);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        ExcelImportController proxy = (ExcelImportController) factory.getProxy();
        doThrow(new org.springframework.dao.DataIntegrityViolationException("private constraint detail",
                new java.sql.SQLException("private SQL detail", "23505"))).when(databases).flush();

        var result = proxy.importDatabases(file(row("Andi", "081234567890", "office@example.com", "")), "company", "test");

        assertEquals(409, result.getStatusCode().value());
        assertEquals("IMPORT_DATA_CHANGED", ((java.util.Map<?, ?>) result.getBody()).get("code"));
        assertFalse(result.getBody().toString().contains("private"));
        assertTrue(manager.rolledBack);
        assertFalse(manager.committed);
        var sequence = inOrder(databases);
        sequence.verify(databases).save(any());
        sequence.verify(databases).flush();
    }

    @Test
    void failureAfterEarlierWritesRollsBackTheImportTransaction() throws Exception {
        RecordingTransactionManager manager = new RecordingTransactionManager();
        ProxyFactory factory = new ProxyFactory(controller);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        ExcelImportController proxy = (ExcelImportController) factory.getProxy();
        doAnswer(invocation -> {
            Database contact = invocation.getArgument(0);
            if ("Budi".equals(contact.getFirstName())) throw new IllegalStateException("forced failure");
            contact.setId(100L);
            return contact;
        }).when(databases).save(any());
        var result = proxy.importDatabases(file(row("Andi", "081234567890", "office@example.com", ""),
                row("Budi", "081234567891", "office@example.com", "")), "company", "test");
        assertEquals(500, result.getStatusCode().value());
        var body = (java.util.Map<?, ?>) result.getBody();
        assertEquals("IMPORT_FAILED", body.get("code"));
        assertTrue(body.get("message").toString().contains("permintaan ini"));
        assertFalse(body.toString().contains("forced failure"));
        assertTrue(manager.rolledBack);
        assertFalse(manager.committed);
        verify(databases, times(2)).save(any());
    }

    @Test
    void sameNameAndPhoneCannotMoveCompanyWithoutExplicitContactEdit() throws Exception {
        Database yogita = contact(89L, "Yogita", "Yasmine", "+6281904164306");
        yogita.setIsActive(false);
        yogita.setCreatedByUserId(9L);
        yogita.setEntryMethod("manual");
        yogita.setLinkedinUrl("https://www.linkedin.com/in/yogita");
        var oldEmail = email(yogita, "old@example.com", true, true);
        yogita.getEmails().add(oldEmail);
        Company destination = Company.builder().id(20L).name("MNC Asia Holding Tbk")
                .address("Alamat master").build();
        when(companies.findAll()).thenReturn(List.of(company, destination));
        when(databases.findAll()).thenReturn(List.of(yogita));
        when(databases.findById(89L)).thenReturn(Optional.of(yogita));
        String[] data = row("Yogita", "081904164306", "yogitayasmine@mncgroup.com", "yogitayasmine@gmail.com");
        data[6] = "Yasmine";
        data[3] = destination.getName();
        data[9] = "New Job";
        var upload = file(data);
        var result = preview(upload);
        assertEquals(0, result.getDuplicateCount());
        assertEquals(1, result.getConflictCount());
        assertEquals(89L, result.getRows().get(0).getExistingDatabaseId());
        verify(databases, never()).save(any());
        assertSame(company, yogita.getCompany());
        var response = controller.importDatabases(upload, "company", "test");
        assertEquals(400, response.getStatusCode().value());
        verify(databases, never()).save(any());
        assertEquals(89L, yogita.getId());
        assertSame(company, yogita.getCompany());
        assertFalse("New Job".equals(yogita.getJobTitle()));
        assertEquals("Alamat master", destination.getAddress());
        assertEquals("Alamat lama", company.getAddress());
        assertEquals("https://www.linkedin.com/in/yogita", yogita.getLinkedinUrl());
        assertEquals(9L, yogita.getCreatedByUserId());
        assertEquals("manual", yogita.getEntryMethod());
        assertFalse(yogita.getIsActive());
        assertTrue(yogita.getEmails().contains(oldEmail));
        assertFalse(yogita.getEmails().stream().anyMatch(e -> "yogitayasmine@gmail.com".equals(e.getEmail())));
    }

    @Test
    void companyMoveUsesNormalizedPhoneAndRejectsMultipleMatchingContacts() throws Exception {
        Database target = contact(1L, "Andi", "Person", null);
        target.setNormalizedPhone("+6281234567890");
        when(databases.findAll()).thenReturn(List.of(target));
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[3] = "New Employer PT";
        assertEquals(1L, preview(file(data)).getRows().get(0).getExistingDatabaseId());
        Database duplicate = contact(2L, "Andi", "Person", "+62 812-3456-7890");
        when(databases.findAll()).thenReturn(List.of(target, duplicate));
        var result = preview(file(data));
        assertEquals(1, result.getConflictCount());
        assertTrue(result.getRows().get(0).getMessage().contains("Target update ambigu"));
        assertEquals(400, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        verify(databases, never()).save(any());
    }

    @Test
    void companyMoveCannotMatchDifferentNamesOrMissingPhoneIdentity() throws Exception {
        Database target = contact(1L, "Andi", "Person", "081234567890");
        when(databases.findAll()).thenReturn(List.of(target));
        String[] data = row("Budi", "081234567890", "office@example.com", "");
        data[3] = "New Employer PT";
        assertEquals(1, preview(file(data)).getConflictCount());
        assertEquals(400, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        target.setMobilePhone(null);
        data[5] = "Andi";
        data[12] = "";
        assertNull(preview(file(data)).getRows().get(0).getExistingDatabaseId());
        assertEquals(400, controller.importDatabases(file(data), "company", "test").getStatusCode().value());
        verify(databases, never()).save(any());
    }

    @Test
    void oversizedCompanyNameIsSkippedBeforeAnyWritesWhileCleanRowsImport() throws Exception {
        String[] dirty = row("Kristiyanto", "081234567890", "office@example.com", "");
        dirty[3] = "x".repeat(330);
        var upload = file(dirty, row("Clean", "081234567891", "office@example.com", ""));
        var result = preview(upload);
        assertEquals(1, result.getConflictCount());
        assertEquals(2, result.getRows().get(0).getRowNum());
        assertTrue(result.getRows().get(0).getMessage().contains("Company Name berisi 330 karakter; maksimal 255"));
        var response = controller.importDatabases(upload, "company", "test");
        assertEquals(200, response.getStatusCode().value());
        var body = (java.util.Map<?, ?>) response.getBody();
        assertEquals(1, body.get("count"));
        assertEquals(1, body.get("skippedCount"));
        verify(databases).save(argThat(d -> "Clean".equals(d.getFirstName())));
        verify(companies, never()).save(argThat(c -> dirty[3].equals(c.getName())));
    }

    @Test
    void companyLengthLimitsAcceptBoundaryAndLongTextButRejectOverflow() throws Exception {
        for (int[] field : new int[][]{{1,255},{2,255},{3,255},{11,50},{15,100},{16,100},{17,100},{20,100},{21,20}}) {
            String[] data = row("Andi", "081234567890", "office@example.com", "");
            data[field[0]] = "1".repeat(field[1]);
            if (field[0] == 11) data[11] = "62" + "1".repeat(48);
            assertEquals(0, preview(file(data)).getConflictCount(), "Boundary column " + field[0]);
            data[field[0]] += "1";
            assertEquals(1, preview(file(data)).getConflictCount(), "Overflow column " + field[0]);
        }
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[2] = "\uD83D\uDE00".repeat(255);
        data[10] = "Long address ".repeat(100);
        data[18] = "Long hardware description ".repeat(100);
        assertEquals(0, preview(file(data)).getConflictCount());
    }

    @Test
    void longWebsiteSurvivesPreviewAndImportWithoutTruncation() throws Exception {
        String[] data = row("Kristiyanto", "081234567890", "office@example.com", "");
        data[3] = "Ivonesia Solusi Data PT";
        data[22] = "https://ivosights.com/ripple10?utm_campaign=" + "x".repeat(286);
        assertEquals(330, data[22].length());
        var upload = file(data);
        assertEquals(0, preview(upload).getConflictCount());
        assertEquals(1, preview(upload).getNewCount());
        var response = controller.importDatabases(upload, "company", "test");
        assertEquals(200, response.getStatusCode().value());
        verify(companies).save(argThat(c -> data[3].equals(c.getName()) && data[22].equals(c.getWebsite())));
        verify(databases).save(argThat(c -> data[22].equals(c.getCompany().getWebsite())));
        assertEquals("TEXT", Company.class.getDeclaredField("website")
                .getAnnotation(jakarta.persistence.Column.class).columnDefinition());
    }

    @Test
    void postalConflictNamesTheDifferentRowAndExplainsWhyMatchingRowsAreHeld() throws Exception {
        List<String[]> data = new ArrayList<>();
        for (int i = 0; i < 47; i++) {
            String[] same = row("Person" + i, "08123456" + String.format("%04d", i), "office@example.com", "");
            same[21] = "12920";
            data.add(same);
        }
        String[] nurul = row("Nurul", "081234569999", "office@example.com", "");
        nurul[6] = "Pratiwi";
        nurul[21] = "12940";
        data.add(nurul);
        for (boolean outlierFirst : List.of(false, true)) {
            if (outlierFirst) { data.remove(nurul); data.add(0, nurul); }
            var upload = file(data.toArray(String[][]::new));
            var result = preview(upload);
            assertEquals(48, result.getConflictCount());
            var different = result.getRows().stream().filter(r -> r.getFirstName().equals("Nurul")).findFirst().orElseThrow();
            var same = result.getRows().stream().filter(r -> r.getFirstName().equals("Person0")).findFirst().orElseThrow();
            assertTrue(different.getMessage().startsWith("Periksa nilai berbeda: Postal Code baris ini '12940'"));
            assertTrue(same.getMessage().startsWith("Ikut tertahan karena perbedaan data perusahaan: Postal Code baris ini '12920'"));
            assertTrue(same.getMessage().contains("'12920' dipakai 47 baris"));
            assertTrue(same.getMessage().contains("#" + different.getRowNum() + " Nurul Pratiwi"));
            assertEquals(400, controller.importDatabases(upload, "company", "test").getStatusCode().value());
        }
        verify(databases, never()).save(any());
        verify(companies, never()).save(any());
    }

    @Test
    void equalSizedPostalGroupsDoNotLabelEitherValueAsTheOutlier() throws Exception {
        String[] first = row("First", "081234567890", "office@example.com", "");
        String[] second = row("Second", "081234567891", "office@example.com", "");
        String[] blank = row("Blank", "081234567892", "office@example.com", "");
        first[21] = "12920";
        second[21] = "12940";
        var result = preview(file(first, second, blank));
        assertEquals(3, result.getConflictCount());
        assertTrue(result.getRows().stream().noneMatch(r -> r.getMessage().contains("Periksa nilai berbeda")));
        assertTrue(result.getRows().get(2).getMessage().contains("Postal Code baris ini kosong"));
        assertTrue(result.getRows().get(0).getMessage().contains("#3 Second Person"));
    }

    @Test
    void everySharedCompanyColumnIdentifiesTheDifferentValueAndContact() throws Exception {
        Object[][] cases = {
                {1, "Nama Group/Holding Company", "holding satu", "holding dua"},
                {2, "Nama Brand", "brand satu", "brand dua"},
                {10, "Address", "alamat satu", "alamat dua"},
                {11, "Office Phone", "6221123456", "6221654321"},
                {15, "Industry", "technology", "manufacturing"},
                {16, "Company Size (Revenue)", "100 miliar", "200 miliar"},
                {17, "Company Size (Employee)", "100", "200"},
                {18, "Company Hardware", "server", "laptop"},
                {20, "City", "jakarta", "bandung"},
                {21, "Postal Code", "12920", "12940"},
                {22, "Company Website", "https://example.com", "https://other.example.com"}
        };
        for (Object[] example : cases) {
            int column = (Integer) example[0];
            String header = (String) example[1], common = (String) example[2], different = (String) example[3];
            String[] first = row("Ahmad", "081234567890", "office@example.com", "");
            String[] second = row("Ronald", "081234567891", "office@example.com", "");
            String[] outlier = row("Nurul", "081234567892", "office@example.com", "");
            outlier[6] = "Pratiwi";
            first[column] = second[column] = common;
            outlier[column] = different;
            var upload = file(first, second, outlier);
            var result = preview(upload);
            assertEquals(3, result.getConflictCount(), header);
            assertTrue(result.getRows().get(2).getMessage().startsWith(
                    "Periksa nilai berbeda: " + header + " baris ini '" + different + "'"), header);
            for (var same : result.getRows().subList(0, 2)) {
                assertTrue(same.getMessage().startsWith(
                        "Ikut tertahan karena perbedaan data perusahaan: " + header), header);
                assertTrue(same.getMessage().contains("'" + common + "' dipakai 2 baris"), header);
                assertTrue(same.getMessage().contains("'" + different + "' dipakai 1 baris: #4 Nurul Pratiwi"), header);
            }
            assertEquals(400, controller.importDatabases(upload, "company", "test").getStatusCode().value(), header);
        }
        verify(databases, never()).save(any());
        verify(companies, never()).save(any());
        verify(groups, never()).save(any());
    }

    @Test
    void branchAfterLinkedinPreviewsAndPersistsTheCorrectLocationInXlsxAndXls() throws Exception {
        String[] data = branchRow("Budi", "081234567890", " Pademangan ", "Alamat Cabang", "021111", "Jakarta");
        data[19] = "https://www.linkedin.com/in/budi";
        data[21] = "14420";
        data[22] = "https://example.com/company";
        for (Workbook workbook : List.of(new XSSFWorkbook(), new HSSFWorkbook())) {
            try (workbook) {
                populateBranchAfterLinkedin(workbook, data);
                var file = upload(workbook);
                assertEquals(1, preview(file).getNewCount());
                assertEquals("Pademangan", preview(file).getRows().get(0).getBranchName());
                assertEquals(200, controller.importDatabases(file, "company", "test").getStatusCode().value());
                assertEquals(1, storedBranches.size());
                CompanyBranch branch = storedBranches.get(0);
                assertEquals("Pademangan", branch.getName());
                assertEquals("Jakarta", branch.getCity());
                assertEquals("14420", branch.getPostalCode());
                assertEquals("Alamat Cabang", branch.getAddress());
                assertEquals("https://example.com/company", company.getWebsite());
                assertEquals("Alamat lama", company.getAddress());
                assertNull(company.getCity()); assertNull(company.getPostalCode());
            }
        }
        verify(databases, times(2)).save(argThat(database -> database.getBranch() == storedBranches.get(0)
                && "https://www.linkedin.com/in/budi".equals(database.getLinkedinUrl())));
    }

    @Test
    void blankBranchAfterLinkedinStillStoresCompanyCityPostalCodeAndWebsite() throws Exception {
        String[] data = branchRow("Budi", "081234567890", "", "Alamat Excel", "021111", "Bandung");
        data[21] = "40111"; data[22] = "https://example.com/bandung";
        var file = branchAfterLinkedinFile(data);
        assertEquals(1, preview(file).getNewCount());
        assertEquals("", preview(file).getRows().get(0).getBranchName());
        assertEquals(200, controller.importDatabases(file, "company", "test").getStatusCode().value());
        assertEquals("Bandung", company.getCity());
        assertEquals("40111", company.getPostalCode());
        assertEquals("https://example.com/bandung", company.getWebsite());
        verify(branches, never()).save(any());
        verify(databases).save(argThat(database -> database.getBranch() == null));
    }

    @Test
    void branchAfterLinkedinValidatesShiftedRequiredFieldsAndFieldLengths() throws Exception {
        for (int column : List.of(20, 22)) {
            String[] data = branchRow("Budi", "081234567890", "Pademangan", "Alamat Cabang", "021111", "Jakarta");
            data[column] = "";
            var file = branchAfterLinkedinFile(data);
            assertEquals(1, preview(file).getIncompleteCount());
            assertTrue(preview(file).getRows().get(0).getMessage().contains(column == 20 ? "City" : "Company Website"));
            assertEquals(400, controller.importDatabases(file, "company", "test").getStatusCode().value());
        }
        for (int column : List.of(20, 21)) {
            String[] data = branchRow("Budi", "081234567890", "Pademangan", "Alamat Cabang", "021111", "Jakarta");
            data[column] = "x".repeat(column == 20 ? 101 : 21);
            var file = branchAfterLinkedinFile(data);
            assertEquals(1, preview(file).getConflictCount());
            assertTrue(preview(file).getRows().get(0).getMessage().contains(column == 20 ? "City" : "Postal Code"));
        }
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
    }

    @Test
    void branchAfterLinkedinRejectsConflictingExistingBranchCityAndPostalCode() throws Exception {
        CompanyBranch branch = existingBranch("Pademangan", "Alamat Cabang", "021111", "Jakarta");
        branch.setPostalCode("14420");
        for (int column : List.of(20, 21)) {
            String[] data = branchRow("Budi", "081234567890", "Pademangan", "Alamat Cabang", "021111", "Jakarta");
            data[21] = "14420";
            data[column] = column == 20 ? "Bandung" : "40111";
            var file = branchAfterLinkedinFile(data);
            assertEquals(1, preview(file).getConflictCount());
            assertTrue(preview(file).getRows().get(0).getMessage().contains(column == 20 ? "City" : "Postal Code"));
            assertEquals(400, controller.importDatabases(file, "company", "test").getStatusCode().value());
        }
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
    }

    @Test
    void branchAfterLinkedinRejectsDuplicateMisplacedAndMalformedHeadersBeforeWrites() throws Exception {
        String[] data = branchRow("Budi", "081234567890", "Pademangan", "Alamat Cabang", "021111", "Jakarta");
        for (String issue : List.of("duplicate", "misplaced", "missing city", "unknown branch")) {
            try (Workbook workbook = new XSSFWorkbook()) {
                populateBranchAfterLinkedin(workbook, data);
                Row headers = workbook.getSheetAt(0).getRow(0);
                switch (issue) {
                    case "duplicate" -> headers.createCell(24).setCellValue("Branch");
                    case "misplaced" -> {
                        headers.getCell(20).setCellValue("City");
                        headers.getCell(21).setCellValue("Cabang/Kantor");
                    }
                    case "missing city" -> headers.getCell(21).setCellValue("Postal Code");
                    case "unknown branch" -> headers.getCell(20).setCellValue("Cabang typo");
                }
                var file = upload(workbook);
                var response = controller.previewImport(file, "company");
                assertEquals(400, response.getStatusCode().value(), issue);
                if (issue.equals("duplicate")) assertTrue(response.getBody().toString().contains("hanya boleh satu"));
                if (issue.equals("missing city")) assertTrue(response.getBody().toString().contains("Kolom 22 harus 'City'"));
                assertEquals(400, controller.importDatabases(file, "company", "test").getStatusCode().value(), issue);
            }
        }
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
    }

    @Test
    void aRowContainingOnlyTheNewBranchColumnIsValidatedInsteadOfSilentlySkipped() throws Exception {
        String[] data = new String[24]; Arrays.fill(data, ""); data[23] = "Pademangan";
        var result = preview(branchAfterLinkedinFile(data));
        assertEquals(1, result.getTotalRows());
        assertEquals("Pademangan", result.getRows().get(0).getBranchName());
        assertNotEquals("NEW", result.getRows().get(0).getStatus());
    }

    @Test
    void optionalBranchColumnImportsItsLocationWithoutWritingToCompany() throws Exception {
        try (Workbook workbook = new XSSFWorkbook()) {
            String[] data = row("Budi", "081234567890", "office@example.com", "");
            data[20] = "Bandung";
            populate(workbook, data);
            Sheet sheet = workbook.getSheetAt(0);
            sheet.getRow(0).createCell(23).setCellValue("Cabang/Kantor");
            sheet.getRow(1).createCell(23).setCellValue(" Pademangan ");
            var file = upload(workbook);
            assertEquals(1, preview(file).getNewCount());
            assertEquals("Pademangan", preview(file).getRows().get(0).getBranchName());
            assertEquals(200, controller.importDatabases(file, "company", "test").getStatusCode().value());
            assertEquals(1, storedBranches.size());
            assertEquals("Alamat Excel", storedBranches.get(0).getAddress());
            assertEquals("Bandung", storedBranches.get(0).getCity());
            assertEquals(company.getId(), storedBranches.get(0).getCompanyId());
            verify(databases).save(argThat(database -> database.getBranch() == storedBranches.get(0)));
            assertEquals("Alamat lama", company.getAddress());
            assertNull(company.getCity());
            assertNull(company.getOfficePhone());
            sheet.getRow(1).getCell(23).setCellValue("");
            assertEquals(1, preview(upload(workbook)).getNewCount());
        }
    }

    @Test
    void twoBcaBranchesShareOneCompanyAndRepeatedImportReusesBothBranchesAndContacts() throws Exception {
        company.setName("BCA"); company.setBrandName("BCA");
        company.setOfficePhone("021900"); company.setCity("Jakarta"); company.setPostalCode("10000");
        List<Database> savedContacts = new ArrayList<>();
        when(databases.findAll()).thenAnswer(invocation -> new ArrayList<>(savedContacts));
        when(databases.findById(anyLong())).thenAnswer(invocation -> savedContacts.stream()
                .filter(contact -> contact.getId().equals(invocation.getArgument(0))).findFirst());
        doAnswer(invocation -> {
            Database contact = invocation.getArgument(0);
            if (contact.getId() == null) { contact.setId(100L + savedContacts.size()); savedContacts.add(contact); }
            return contact;
        }).when(databases).save(any());
        String[] first = branchRow("Andi", "081234567890", " Pademangan ", "Alamat Pademangan", "021111", "Jakarta");
        String[] second = branchRow("Budi", "081234567891", "Bandung", "Alamat Bandung", "022222", "Bandung");
        first[2] = second[2] = "BCA"; first[3] = second[3] = "BCA";
        var file = branchFile(first, second);
        assertEquals(2, preview(file).getNewCount());
        assertEquals(0, preview(file).getConflictCount());
        assertEquals(200, controller.importDatabases(file, "company", "test").getStatusCode().value());
        assertEquals(2, storedBranches.size()); assertEquals(2, savedContacts.size());
        assertSame(company, savedContacts.get(0).getCompany()); assertSame(company, savedContacts.get(1).getCompany());
        assertNotEquals(savedContacts.get(0).getBranch().getId(), savedContacts.get(1).getBranch().getId());
        assertEquals("Alamat Pademangan", savedContacts.get(0).getBranch().getAddress());
        assertEquals("Alamat Bandung", savedContacts.get(1).getBranch().getAddress());
        first[23] = "pAdEmAnGaN";
        var repeated = branchFile(first, second);
        assertEquals(2, preview(repeated).getDuplicateCount());
        assertEquals(200, controller.importDatabases(repeated, "company", "test").getStatusCode().value());
        assertEquals(2, storedBranches.size()); assertEquals(2, savedContacts.size());
        assertEquals("Alamat lama", company.getAddress()); assertEquals("021900", company.getOfficePhone());
        assertEquals("Jakarta", company.getCity()); assertEquals("10000", company.getPostalCode());
    }

    @Test
    void locationConflictsWithinSameBranchBlockAllItsRowsButDifferentBranchesKeepDifferentAddresses() throws Exception {
        for (int column : List.of(10, 11, 20, 21)) {
            String[] first = branchRow("Andi", "081234567890", "Pademangan", "Alamat Satu", "021111", "Jakarta");
            String[] second = branchRow("Budi", "081234567891", " pademangan ", "Alamat Satu", "021111", "Jakarta");
            first[21] = second[21] = "10000";
            second[column] = column == 11 ? "022222" : "Different";
            for (var file : List.of(branchFile(first, second), branchAfterLinkedinFile(first, second))) {
                assertEquals(2, preview(file).getConflictCount(), "column " + column);
                assertTrue(preview(file).getRows().get(0).getMessage().contains("Semua 2 baris cabang Pademangan ditahan"));
                assertEquals(400, controller.importDatabases(file, "company", "test").getStatusCode().value());
            }
        }
        String[] first = branchRow("Andi", "081234567890", "Pademangan", "Alamat Satu", "021111", "Jakarta");
        String[] second = branchRow("Budi", "081234567891", "Bandung", "Alamat Dua", "022222", "Bandung");
        second[15] = "Other Industry";
        assertEquals(2, preview(branchFile(first, second)).getConflictCount(), "Company industry is still shared");
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
    }

    @Test
    void conflictInOneBranchDoesNotBlockAnotherBranchAtSameCompany() throws Exception {
        String[] first = branchRow("Andi", "081234567890", "Pademangan", "Alamat Satu", "021111", "Jakarta");
        String[] second = branchRow("Budi", "081234567891", "Pademangan", "Alamat Salah", "021111", "Jakarta");
        String[] third = branchRow("Cici", "081234567892", "Bandung", "Alamat Bandung", "022222", "Bandung");
        var upload = branchFile(first, second, third);
        assertEquals(2, preview(upload).getConflictCount()); assertEquals(1, preview(upload).getNewCount());
        assertEquals(200, controller.importDatabases(upload, "company", "test").getStatusCode().value());
        assertEquals(1, storedBranches.size()); assertEquals("Bandung", storedBranches.get(0).getName());
        verify(databases).save(argThat(contact -> "Cici".equals(contact.getFirstName())));
    }

    @Test
    void legacyAndBlankBranchColumnRetainAssignmentAndUseBranchValuesForCompleteness() throws Exception {
        CompanyBranch branch = existingBranch("Pademangan", "Alamat Cabang", "021111", "Bandung");
        Database target = contact(77L, "Andi", "Person", "081234567890"); target.setBranch(branch);
        when(databases.findAll()).thenReturn(List.of(target)); when(databases.findById(77L)).thenReturn(Optional.of(target));
        company.setCity("Jakarta"); company.setOfficePhone("021999");
        String[] data = row("Andi", "081234567890", "office@example.com", "");
        data[10] = data[11] = data[20] = "";
        for (MockMultipartFile upload : List.of(file(data), branchFile(Arrays.copyOf(data, 24)),
                branchAfterLinkedinFile(Arrays.copyOf(data, 24)))) {
            assertEquals(1, preview(upload).getDuplicateCount());
            assertEquals("Pademangan", preview(upload).getRows().get(0).getBranchName());
            assertEquals(200, controller.importDatabases(upload, "company", "test").getStatusCode().value());
            assertSame(branch, target.getBranch());
            assertEquals("Alamat Cabang", branch.getAddress()); assertEquals("Bandung", branch.getCity());
            assertEquals("Alamat lama", company.getAddress()); assertEquals("021999", company.getOfficePhone());
        }
        branch.setAddress(null); branch.setCity(null);
        var incomplete = preview(file(data));
        assertEquals(1, incomplete.getIncompleteCount());
        assertTrue(incomplete.getRows().get(0).getMessage().contains("Address"));
        assertTrue(incomplete.getRows().get(0).getMessage().contains("City"));
    }

    @Test
    void existingBranchLocationsAreReusedButConflictingValuesAndAssignmentMovesAreRejected() throws Exception {
        CompanyBranch branch = existingBranch("Pademangan", "Alamat Cabang", "021111", "Bandung");
        String[] data = branchRow("Andi", "081234567890", "pademangan", "Alamat Cabang", "021111", "Bandung");
        data[10] = data[11] = data[20] = "";
        assertEquals(1, preview(branchFile(data)).getNewCount(), "New contact can reuse the branch's location");
        data[10] = "Alamat Lain";
        assertEquals(1, preview(branchFile(data)).getConflictCount());
        assertEquals(400, controller.importDatabases(branchFile(data), "company", "test").getStatusCode().value());
        Database target = contact(77L, "Andi", "Person", "081234567890"); target.setBranch(branch);
        when(databases.findAll()).thenReturn(List.of(target));
        data[23] = "Bandung";
        assertEquals(1, preview(branchFile(data)).getConflictCount());
        assertTrue(preview(branchFile(data)).getRows().get(0).getMessage().contains("form kontak"));
        data[3] = "New Employer PT"; data[23] = "";
        assertEquals(1, preview(branchFile(data)).getConflictCount());
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
        assertSame(branch, target.getBranch()); assertEquals("Alamat Cabang", branch.getAddress());
    }

    @Test
    void newCompanyHasNoHeadquartersLocationCopiedFromBranchesAndNamesAreScopedToCompany() throws Exception {
        existingBranch("Pademangan", "Alamat Perusahaan Lama", "021111", "Jakarta");
        when(companies.save(any())).thenAnswer(invocation -> {
            Company saved = invocation.getArgument(0); if (saved.getId() == null) saved.setId(20L); return saved;
        });
        String[] data = branchRow("Budi", "081234567890", "Pademangan", "Alamat BCA", "022222", "Bandung"); data[3] = "BCA";
        assertEquals(1, preview(branchFile(data)).getNewCount());
        assertEquals(200, controller.importDatabases(branchFile(data), "company", "test").getStatusCode().value());
        assertEquals(2, storedBranches.size());
        assertEquals(20L, storedBranches.get(1).getCompanyId()); assertEquals("Alamat BCA", storedBranches.get(1).getAddress());
        verify(companies).save(argThat(saved -> saved.getId() == 20L && saved.getAddress() == null
                && saved.getOfficePhone() == null && saved.getCity() == null && saved.getPostalCode() == null));
    }

    @Test
    void ambiguousBranchesOversizedNamesAndRepeatedOptionalHeadersAreRejected() throws Exception {
        existingBranch("Pademangan", "Alamat", "021111", "Jakarta");
        existingBranch("pademangan", "Alamat", "021111", "Jakarta");
        String[] data = branchRow("Andi", "081234567890", "Pademangan", "Alamat", "021111", "Jakarta");
        assertTrue(preview(branchFile(data)).getRows().get(0).getMessage().contains("Cabang ambigu"));
        data[23] = "x".repeat(256);
        assertTrue(preview(branchFile(data)).getRows().get(0).getMessage().contains("maksimal 255"));
        try (Workbook workbook = new XSSFWorkbook()) {
            populate(workbook, data);
            workbook.getSheetAt(0).getRow(0).createCell(23).setCellValue("Cabang/Kantor");
            workbook.getSheetAt(0).getRow(0).createCell(24).setCellValue("Branch");
            assertEquals(400, controller.previewImport(upload(workbook), "company").getStatusCode().value());
        }
        verify(branches, never()).save(any()); verify(companies, never()).save(any()); verify(databases, never()).save(any());
    }

    @Test
    void newContactsUpdateExistingBranchPhoneAndBlankPhoneRetainsIt() throws Exception {
        CompanyBranch branch = existingBranch("Sukasari", "Alamat Cabang", "(+62)227303049", "Bandung");
        String[] first = branchRow("Miftahul", "081234567890", "Sukasari", "Alamat Cabang", "8111317193", "Bandung");
        String[] second = branchRow("Firman", "081234567891", "Sukasari", "Alamat Cabang", "8111317193", "Bandung");
        var upload = branchAfterLinkedinFile(first, second);
        assertEquals(2, preview(upload).getNewCount());
        assertEquals("(+62)227303049", branch.getOfficePhone(), "Preview must not mutate the branch");
        var result = controller.importDatabases(upload, "company", "test");
        assertEquals(200, result.getStatusCode().value());
        assertEquals(2, ((java.util.Map<?, ?>) result.getBody()).get("newCount"));
        assertEquals(0, ((java.util.Map<?, ?>) result.getBody()).get("skippedCount"));
        assertEquals("628111317193", branch.getOfficePhone());
        verify(databases, times(2)).save(argThat(contact -> contact.getBranch() == branch));
        first[11] = "";
        assertEquals(200, controller.importDatabases(branchAfterLinkedinFile(first), "company", "test").getStatusCode().value());
        assertEquals("628111317193", branch.getOfficePhone());
        first[11] = "022999999";
        assertEquals(2, preview(branchAfterLinkedinFile(first, second)).getConflictCount(),
                "Different phones for one branch within the same file remain ambiguous");
    }
    private CompanyBranch existingBranch(String name, String address, String phone, String city) {
        CompanyBranch branch = CompanyBranch.builder().id(1000L + storedBranches.size()).companyId(company.getId())
                .name(name).address(address).officePhone(phone).city(city).build();
        storedBranches.add(branch); return branch;
    }

    private String[] branchRow(String first, String mobile, String branch, String address, String officePhone, String city) {
        String[] data = Arrays.copyOf(row(first, mobile, "office@example.com", ""), 24);
        data[10] = address; data[11] = officePhone; data[20] = city; data[23] = branch;
        return data;
    }

    private MockMultipartFile branchFile(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook()) {
            populate(workbook, rows);
            workbook.getSheetAt(0).getRow(0).createCell(23).setCellValue("Cabang/Kantor");
            return upload(workbook);
        }
    }

    private MockMultipartFile branchAfterLinkedinFile(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook()) {
            populateBranchAfterLinkedin(workbook, rows);
            return upload(workbook);
        }
    }

    private void populateBranchAfterLinkedin(Workbook workbook, String[]... rows) {
        populate(workbook, rows);
        Sheet sheet = workbook.getSheetAt(0);
        sheet.getRow(0).createCell(23).setCellValue("Cabang/Kantor");
        for (Row row : sheet) {
            Cell branch = row.getCell(23);
            String name = branch == null ? "" : branch.getStringCellValue();
            for (int column = 22; column >= 20; column--) {
                row.createCell(column + 1).setCellValue(row.getCell(column).getStringCellValue());
            }
            row.createCell(20).setCellValue(name);
        }
    }

    private Database contact(long id, String first, String last, String phone) {
        return Database.builder().id(id).firstName(first).lastName(last).mobilePhone(phone)
                .company(company).emails(new ArrayList<>()).build();
    }

    private DatabaseEmail email(Database target, String address, boolean corporate, boolean primary) {
        return DatabaseEmail.builder().database(target).email(address).isCorporate(corporate)
                .emailType(corporate ? "company" : "personal").isPrimary(primary).build();
    }

    private String[] row(String first, String mobile, String companyEmail, String personalEmail) {
        return new String[]{"1", "Example Group", "Example", "Example PT", "Mr", first, "Person",
                "Manager", "IT", "IT Manager", "Alamat Excel", "021123456", mobile, companyEmail,
                personalEmail, "Technology", "", "", "", "", "Jakarta", "", "https://example.com"};
    }

    private MockMultipartFile file(String[]... rows) throws Exception {
        try (Workbook workbook = new XSSFWorkbook()) {
            populate(workbook, rows);
            return upload(workbook);
        }
    }

    @SuppressWarnings("unchecked")
    private void populate(Workbook workbook, String[]... rows) {
        Sheet sheet = workbook.createSheet();
        List<String> headers = (List<String>) ReflectionTestUtils.getField(ExcelImportController.class, "HEADERS");
        List<List<String>> all = new ArrayList<>();
        all.add(headers);
        Arrays.stream(rows).map(Arrays::asList).forEach(all::add);
        for (int r = 0; r < all.size(); r++) {
            Row row = sheet.createRow(r);
            for (int c = 0; c < all.get(r).size(); c++) row.createCell(c).setCellValue(all.get(r).get(c));
        }
    }

    private MockMultipartFile upload(Workbook workbook) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        workbook.write(output);
        return new MockMultipartFile("file", "test.xlsx", "application/octet-stream", output.toByteArray());
    }

    private ExcelImportController.ImportPreviewResponse preview(MockMultipartFile file) {
        var response = controller.previewImport(file, "company");
        assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
        return (ExcelImportController.ImportPreviewResponse) response.getBody();
    }

    private static class RecordingTransactionManager extends AbstractPlatformTransactionManager {
        boolean committed;
        boolean rolledBack;
        protected Object doGetTransaction() { return new Object(); }
        protected void doBegin(Object transaction, TransactionDefinition definition) {}
        protected void doCommit(DefaultTransactionStatus status) { committed = true; }
        protected void doRollback(DefaultTransactionStatus status) { rolledBack = true; }
    }
}
