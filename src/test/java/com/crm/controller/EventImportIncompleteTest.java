package com.crm.controller;

import com.crm.domain.*;
import com.crm.domain.Database;
import com.crm.repository.*;
import com.crm.service.AuditLogService;
import com.crm.service.SecurityHelper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EventImportIncompleteTest {
    private final EventController controller=new EventController();
    private final EventRepository events=mock(EventRepository.class);
    private final DatabaseRepository databases=mock(DatabaseRepository.class);
    private final DatabaseEmailRepository emails=mock(DatabaseEmailRepository.class);
    private final EventParticipantRepository participants=mock(EventParticipantRepository.class);
    private final CompanyRepository companies=mock(CompanyRepository.class);
    private final GroupRepository groups=mock(GroupRepository.class);
    private final List<Database> contacts=new ArrayList<>();
    private final List<DatabaseEmail> addresses=new ArrayList<>();
    private final List<EventParticipant> links=new ArrayList<>();
    private final AtomicLong ids=new AtomicLong(100);

    @BeforeEach void setup() {
        var security=mock(SecurityHelper.class); var user=AppUser.builder().id(7L).build();
        when(security.getAuthenticatedUser("test")).thenReturn(user);
        when(security.hasAnyRole(user,Role.ADMIN,Role.MANAGER)).thenReturn(true);
        when(security.hasRole(user,Role.ADMIN)).thenReturn(true);
        when(events.findById(anyLong())).thenAnswer(call->Optional.of(Event.builder().id(call.getArgument(0)).name("Anonymous event").syncDestination(DatabaseDestination.COMPANY).build()));
        when(events.findForSyncById(anyLong())).thenAnswer(call->events.findById(call.getArgument(0)));
        when(databases.findAll()).thenAnswer(call->new ArrayList<>(contacts));
        when(databases.findById(anyLong())).thenAnswer(call->contacts.stream().filter(row->row.getId().equals(call.getArgument(0))).findFirst());
        when(databases.save(any())).thenAnswer(call->{
            Database contact=call.getArgument(0); if(contact.getId()==null)contact.setId(ids.incrementAndGet());
            if(contacts.stream().noneMatch(row->row.getId().equals(contact.getId())))contacts.add(contact); return contact;
        });
        when(companies.save(any())).thenAnswer(call->{Company company=call.getArgument(0); if(company.getId()==null)company.setId(ids.incrementAndGet()); return company;});
        when(emails.findAllByEmailIgnoreCase(anyString())).thenAnswer(call->addresses.stream().filter(row->row.getEmail().equalsIgnoreCase(call.getArgument(0))).toList());
        when(emails.save(any())).thenAnswer(call->{DatabaseEmail email=call.getArgument(0); email.setId(ids.incrementAndGet()); addresses.add(email); return email;});
        when(participants.findByEventId(anyLong())).thenAnswer(call->links.stream().filter(row->row.getEvent().getId().equals(call.getArgument(0))).toList());
        when(participants.findByEventIdAndDatabaseId(anyLong(),anyLong())).thenAnswer(call->links.stream()
                .filter(row->row.getEvent().getId().equals(call.getArgument(0))&&row.getDatabase().getId().equals(call.getArgument(1))).findFirst());
        when(participants.save(any())).thenAnswer(call->{EventParticipant row=call.getArgument(0);row.setId(ids.incrementAndGet());links.add(row);return row;});
        ReflectionTestUtils.setField(controller,"securityHelper",security); ReflectionTestUtils.setField(controller,"eventRepository",events);
        ReflectionTestUtils.setField(controller,"databaseRepository",databases); ReflectionTestUtils.setField(controller,"databaseEmailRepository",emails);
        ReflectionTestUtils.setField(controller,"eventParticipantRepository",participants); ReflectionTestUtils.setField(controller,"companyRepository",companies);
        ReflectionTestUtils.setField(controller,"groupRepository",groups); ReflectionTestUtils.setField(controller,"auditLogService",mock(AuditLogService.class));
        ExcelReaderFixture.install(controller, databases, participants);
    }

    @Test void incompleteEmailOnlyAndPhoneOnlyRowsImportWithSoftMetadataAndRemainGloballyDirty() throws Exception {
        var file=file(new String[]{"Alya","","alya@gmail.com","",""},new String[]{"Bima","","","081234567890",""},new String[]{"","","","",""});
        var preview=controller.validateEventParticipantsImport(1L,file,"request",null,"test");
        assertEquals(200,preview.getStatusCode().value());
        Map<?,?> body=(Map<?,?>)preview.getBody(); Map<?,?> summary=(Map<?,?>)body.get("summary");
        assertEquals(2,summary.get("validCount"));assertEquals(0,summary.get("errorCount"));assertEquals(1,summary.get("blankCount"));
        List<?> rows=(List<?>)body.get("rows");
        assertEquals(List.of(),((Map<?,?>)rows.get(0)).get("issues"));
        assertTrue(((List<?>)((Map<?,?>)rows.get(0)).get("missingFields")).containsAll(List.of("Company Name","Mobile Phone","Last Name")));
        assertEquals(1,((List<?>)((Map<?,?>)rows.get(0)).get("warnings")).size());
        assertEquals(List.of(),((Map<?,?>)rows.get(1)).get("warnings"));
        verify(databases,never()).save(any());verify(participants,never()).save(any());
        assertEquals(200,controller.importEventParticipants(1L,file,"request",null,"test").getStatusCode().value());
        assertEquals(2,contacts.size());assertEquals(1,addresses.size());assertEquals(2,links.size());
        for(Database contact:contacts){
            assertNull(contact.getCompany());assertNull(contact.getPositionLevel());assertNull(contact.getSalutation());
            assertTrue(contact.getLastName()==null||contact.getLastName().isEmpty());
            assertTrue((Boolean)ReflectionTestUtils.invokeMethod(new DatabaseController(),"isIncomplete",contact));
            assertEquals(7L,contact.getCreatedByUserId());assertEquals("excel_import",contact.getEntryMethod());
        }
        assertEquals("alya@gmail.com",addresses.get(0).getEmail()); // Old CRM email policy is preserved.
        for(EventParticipant link:links){assertEquals("[Origin: Request]",link.getNotes());assertEquals("pending",link.getPreEventApprovalStatus());}
        verify(companies,never()).save(any());verify(groups,never()).save(any());
    }

    @Test void nonAdjacentDuplicatesAreCountedTheSameInPreviewAndSave() throws Exception {
        var batch = file(new String[]{"Alya","Demo","","081234567890",""},
                new String[]{"Bima","Demo","bima@school.example","",""},
                new String[]{" alya ","demo","","+62 812-3456-7890",""});
        Map<?, ?> preview = (Map<?, ?>) controller.validateEventParticipantsImport(1L,batch,"request",null,"test").getBody();
        var summary = (Map<?, ?>) preview.get("summary");
        assertEquals(2, summary.get("validCount"));
        assertEquals(1, summary.get("duplicateCount"));
        assertEquals("duplicate", ((Map<?, ?>) ((List<?>) preview.get("rows")).get(2)).get("status"));
        assertTrue(contacts.isEmpty());
        Map<?, ?> saved = (Map<?, ?>) controller.importEventParticipants(1L,batch,"request",null,"test").getBody();
        assertEquals(summary.get("validCount"), saved.get("addedParticipants"));
        assertEquals(summary.get("duplicateCount"), saved.get("skippedParticipants"));
    }

    @Test void phoneOnlyDuplicatesWithinFileAndAcrossEventsReuseTheExactNamedProfile() throws Exception {
        var batch=file(new String[]{"Alya","Demo","","081234567890",""},new String[]{"Alya","Demo","","+62 812-3456-7890",""});
        assertEquals(200,controller.importEventParticipants(1L,batch,"request",null,"test").getStatusCode().value());
        var later=file(new String[]{" alya ","DEMO","","81234567890",""});
        assertEquals(200,controller.importEventParticipants(2L,later,"pre_event",null,"test").getStatusCode().value());
        assertEquals(200,controller.importEventParticipants(1L,later,"request",null,"test").getStatusCode().value());
        assertEquals(1,contacts.size());assertEquals(2,links.size());assertTrue(addresses.isEmpty());
        assertEquals("6281234567890",contacts.get(0).getNormalizedPhone());assertNull(links.get(1).getNotes());
        assertEquals("pending",links.get(1).getPreEventApprovalStatus());
    }

    @Test void campusEmailIdentityReusesProfileAndPreservesCompanyBranchEmailOwnershipAndCredit() throws Exception {
        Database old=oldContact("Alya","Demo","alya@campus.ac.id","081234567890");
        Company company=Company.builder().id(20L).name("Existing Employer").build();
        CompanyBranch branch=CompanyBranch.builder().id(21L).companyId(20L).name("Existing office").build();
        old.setCompany(company);old.setBranch(branch);old.setCreatedByUserId(99L);old.setEntryMethod("manual");
        DatabaseEmail original=old.getEmails().get(0);
        var file=file(new String[]{"ALYA","Demo","ALYA@CAMPUS.AC.ID","",""});
        for(long eventId:List.of(1L,2L,1L))assertEquals(200,controller.importEventParticipants(eventId,file,"request",null,"test").getStatusCode().value());
        assertEquals(1,contacts.size());assertEquals(2,links.size());assertEquals(1,addresses.size());assertSame(original,addresses.get(0));
        assertSame(company,old.getCompany());assertSame(branch,old.getBranch());assertEquals(99L,old.getCreatedByUserId());assertEquals("manual",old.getEntryMethod());
        verify(companies,never()).save(any());
    }

    @Test void noValidChannelRejectsBeforeAnyWrites() throws Exception {
        for (String[] row : List.of(new String[]{"Alya", "", "", "", ""},
                new String[]{"Alya", "", "broken@", "123", ""}, new String[]{"Alya", "", "broken@", "+", ""},
                new String[]{"Alya", "", "", "call 081234567890", ""})) {
            var file=file(row); assertEquals("error",previewRow(file).get("status"));
            assertEquals(400,controller.importEventParticipants(1L,file,"request",null,"test").getStatusCode().value());
        }
        verify(databases,never()).save(any());verify(emails,never()).save(any());verify(participants,never()).save(any());verify(companies,never()).save(any());
    }

    @Test void explicitDifferentCompanyAndAmbiguousIdentityAreRejectedWithoutLosingTheExistingBranch() throws Exception {
        Database old=oldContact("Alya","Demo","alya@example.org","081234567890");
        Company company=Company.builder().id(20L).name("Employer A").build();
        CompanyBranch branch=CompanyBranch.builder().id(21L).companyId(20L).name("Existing office").build();old.setCompany(company);old.setBranch(branch);
        for(String[] row:List.of(new String[]{"Alya","Demo","","81234567890","Employer B"},new String[]{"Alya","Demo","alya@example.org","","Employer B"})){
            var file=file(row);assertTrue(previewRow(file).get("issues").toString().contains("Edit kontak"));
            assertEquals(400,controller.importEventParticipants(1L,file,"request",null,"test").getStatusCode().value());
        }
        oldContact("Alya","Demo","other@example.org","+6281234567890");
        var ambiguous=file(new String[]{"Alya","Demo","","081234567890",""});
        assertTrue(previewRow(ambiguous).get("issues").toString().contains("beberapa profil"));
        assertEquals(400,controller.importEventParticipants(1L,ambiguous,"request",null,"test").getStatusCode().value());
        assertSame(company,old.getCompany());assertSame(branch,old.getBranch());verify(databases,never()).save(any());verify(companies,never()).save(any());
    }

    @Test void sharedEmailAcrossPersonalAndOfficeColumnsMustBeHeldBeforeAnySaveInEitherOrder() throws Exception {
        String[] headers = {"First Name", "Company Email Address", "Personal Email Address"};
        String[] office = {"Alya","address@example.org",""};
        String[] person = {"Bima","","ADDRESS@example.org"};
        for (boolean reverse : List.of(true,false)) {
            var upload = workbook(headers, reverse ? person : office, reverse ? office : person);
            var result = controller.validateEventParticipantsImport(1L,upload,"request","company","test");
            var summary = (Map<?,?>)((Map<?,?>)result.getBody()).get("summary");
            assertEquals(2,summary.get("conflictCount"));
            assertEquals(0,summary.get("validCount"));
            assertEquals(400,controller.importEventParticipants(1L,upload,"request","company","test").getStatusCode().value());
            verify(databases,never()).save(any());
        }
        var officeOnly = workbook(headers,office,new String[]{"Bima","address@example.org",""});
        assertEquals(200,controller.importEventParticipants(1L,officeOnly,"request","company","test").getStatusCode().value());
        assertEquals(2,links.size());
    }

    @Test void sharedOfficeEmailRemainsAllowedButPersonalOwnershipConflictStillBlocks() throws Exception {
        oldContact("Alya","Demo","office@example.org","");
        var office=file(new String[]{"Bima","Demo","office@example.org","",""});
        assertEquals(200,controller.importEventParticipants(1L,office,"request",null,"test").getStatusCode().value());
        assertEquals(2,contacts.size());assertEquals(2,addresses.size());
        var personal=workbook(new String[]{"First Name","Last Name","Personal Email Address"},new String[]{"Other","Demo","office@example.org"});
        assertEquals(400,controller.importEventParticipants(1L,personal,"request",null,"test").getStatusCode().value());
        assertEquals(2,contacts.size());assertEquals(1,links.size());
    }

    @Test void sameNameWithUnresolvedDifferentPhonesIsHeldInsteadOfMergedOrDuplicated() throws Exception {
        oldContact("Alex","Demo","alex@example.org","081200000001");
        var file=file(new String[]{"Alex","Demo","other@example.org","081200000002",""});
        assertTrue(previewRow(file).get("issues").toString().contains("nomor HP berbeda"));
        assertEquals(400,controller.importEventParticipants(1L,file,"request",null,"test").getStatusCode().value());
        assertEquals(1,contacts.size());assertEquals(1,addresses.size());assertTrue(links.isEmpty());
        verify(databases,never()).save(any());verify(emails,never()).save(any());verify(participants,never()).save(any());
    }


    @Test void multiplePhoneNumbersRemainSeparateAndEveryNumberCanMatchTheSameProfile() throws Exception {
        long eventId=1;
        for(String separator:List.of(", ","; "," / "," | ","\n","\r\n")){
            var batch=file(new String[]{"Alya","Demo","","0812-8777-2967"+separator+"0811-909-939",""});
            var row=(Map<?,?>)((List<?>)((Map<?,?>)controller.validateEventParticipantsImport(eventId,batch,"request",null,"test").getBody()).get("rows")).get(0);assertEquals("valid",row.get("status"));
            assertEquals("081287772967, 0811909939",row.get("mobilePhone"));
            assertEquals(200,controller.importEventParticipants(eventId++,batch,"request",null,"test").getStatusCode().value());
        }
        var secondNumber=file(new String[]{"ALYA","Demo","","+62 811-909-939",""});
        assertEquals(contacts.get(0).getId(),previewRow(secondNumber).get("existingDatabaseId"));
        assertEquals(200,controller.importEventParticipants(eventId++,secondNumber,"request",null,"test").getStatusCode().value());
        var extraNumber=file(new String[]{"Alya","Demo","","62811909939; 0821-1234-5678",""});
        assertEquals(200,controller.importEventParticipants(eventId++,extraNumber,"request",null,"test").getStatusCode().value());
        var reordered=file(new String[]{"Alya","Demo","","6282112345678 | 6281287772967 | 62811909939",""});
        assertEquals(200,controller.importEventParticipants(eventId++,reordered,"request",null,"test").getStatusCode().value());
        assertEquals(1,contacts.size());assertEquals(eventId-1,links.size());
        assertEquals("081287772967, 0811909939, 082112345678",contacts.get(0).getMobilePhone());
        assertEquals("6281287772967",contacts.get(0).getNormalizedPhone());
        assertTrue(addresses.isEmpty());
    }

    @Test void excelCountryCodeAndBulletFormattingMatchExistingContactsAndKeepDifferentNumbers() throws Exception {
        var owner = oldContact("Alya","Demo","alya@example.org","081234567890");
        var upload = workbook(new String[]{"First Name","Last Name","Company Email Address","Mobile Phone","Office Phone","Company Name"},
                new String[]{"Alya","Demo","- alya@example.org, -other@example.org","(+62) 812-3456-7890, (+62)811909939","(+62-21) 555-8899","Demo"});
        var preview = previewRow(upload);
        assertEquals("valid",preview.get("status"));
        assertEquals(owner.getId(),preview.get("existingDatabaseId"));
        assertEquals("081234567890, +62811909939",preview.get("mobilePhone"));
        assertEquals(200,controller.importEventParticipants(1L,upload,"request",null,"test").getStatusCode().value());
        assertEquals(1,contacts.size());
        assertEquals("+62215558899",owner.getCompany().getOfficePhone());
        assertEquals(2,addresses.size());
        assertEquals("-other@example.org",addresses.get(1).getEmail());
        assertEquals("duplicate",previewRow(file(new String[]{"Alya","Demo","","(+62) 081234567890",""})).get("status"));
    }

    @Test void ambiguousNumbersAndBrokenEmailTokensRemainBlocked() throws Exception {
        for (String number : List.of("(+62)6281234567890","(+62)+6281234567890","(+62)8123456 81234567890","(+62)8","(+62)8123456 (office)")) {
            assertEquals("error",previewRow(file(new String[]{"Alya","Demo","",number,""})).get("status"));
        }
        assertEquals("error",previewRow(file(new String[]{"Alya","Demo","- bad address@example.org","",""})).get("status"));
    }

    @Test void badTokensAreDroppedWithoutInventingNumbersOrExceedingStorageLimits() throws Exception {
        String oversized="111111111111111, 222222222222222, 333333333333333, 444444444444444";
        for (String phone : List.of("081287772967, call 0811909939", "081287772967 / 123", "081287772967, +", "081287772967,")) {
            var row = previewRow(file(new String[]{"Alya", "Demo", "alya@example.org", phone, ""}));
            assertEquals("valid", row.get("status"));
            assertEquals("081287772967", row.get("mobilePhone"));
            assertEquals(true, row.get("ignoredInvalidValues"));
        }
        var tooLong = file(new String[]{"Alya", "Demo", "alya@example.org", oversized, ""});
        assertEquals("error", previewRow(tooLong).get("status"));
        assertEquals(400, controller.importEventParticipants(1L, tooLong, "request", null, "test").getStatusCode().value());
        for (String office : List.of("0211234567; ext 12", oversized)) {
            var batch = workbook(new String[]{"First Name", "Company Email Address", "Office Phone"},
                    new String[]{"Alya", "alya@example.org", office});
            var row = previewRow(batch);
            assertEquals("valid", row.get("status"));
            assertEquals(true, row.get("ignoredInvalidValues"));
        }
        oldContact("Alya","Demo","alya@example.org","111111111111111,222222222222222,333333333333333");
        var mergedTooLong=file(new String[]{"Alya","Demo","alya@example.org","444444444444444",""});
        assertTrue(previewRow(mergedTooLong).get("issues").toString().contains("50 karakter"));
        assertEquals(400,controller.importEventParticipants(1L,mergedTooLong,"request",null,"test").getStatusCode().value());
        verify(databases,never()).save(any());verify(participants,never()).save(any());verify(emails,never()).save(any());verify(companies,never()).save(any());
    }

    @Test void officePhoneListsRemainSeparateAndMalformedStoredMobileMustBeReviewedBeforeMerging() throws Exception {
        var office=workbook(new String[]{"First Name","Company Email Address","Company Name","Office Phone"},
                new String[]{"Bima","bima@example.org","Employer A","021-1234567 / 021-7654321"});
        assertEquals("valid",previewRow(office).get("status"));
        assertEquals(200,controller.importEventParticipants(1L,office,"request",null,"test").getStatusCode().value());
        verify(companies).save(argThat(company->"0211234567, 0217654321".equals(company.getOfficePhone())));
        Database old=oldContact("Alya","Demo","alya@example.org","0812877729670811909939");
        var incoming=file(new String[]{"Alya","Demo","alya@example.org","081287772967",""});
        assertTrue(previewRow(incoming).get("issues").toString().contains("HP tersimpan tidak valid"));
        assertEquals(400,controller.importEventParticipants(2L,incoming,"request",null,"test").getStatusCode().value());
        assertEquals("0812877729670811909939",old.getMobilePhone());
        var emailOnly=file(new String[]{"Alya","Demo","alya@example.org","",""});
        assertEquals("valid",previewRow(emailOnly).get("status"));
        assertEquals(200,controller.importEventParticipants(2L,emailOnly,"request",null,"test").getStatusCode().value());
        assertEquals("0812877729670811909939",old.getMobilePhone());
    }

    @Test void sharedSecondaryPhoneStillRejectsAmbiguousProfiles() throws Exception {
        oldContact("Alya","Demo","alya@example.org","081287772967, 0811909939");
        oldContact("Alya","Demo","other@example.org","+62 811-909-939");
        var batch=file(new String[]{"Alya","Demo","","62811909939",""});
        assertTrue(previewRow(batch).get("issues").toString().contains("beberapa profil"));
        assertEquals(400,controller.importEventParticipants(1L,batch,"request",null,"test").getStatusCode().value());
        verify(databases,never()).save(any());verify(participants,never()).save(any());
    }


    @Test void unnamedEmailOnlyAndPhoneOnlyRowsImportAndRepeatWithoutInventingNames() throws Exception {
        var batch=file(new String[]{"","","unnamed@example.invalid","",""},new String[]{"","","","081400003333",""});
        var preview=controller.validateEventParticipantsImport(1L,batch,"request",null,"test");
        Map<?,?> summary=(Map<?,?>)((Map<?,?>)preview.getBody()).get("summary");
        assertEquals(2,summary.get("validCount"));assertEquals(0,summary.get("errorCount"));
        assertTrue(((List<?>)previewRow(batch).get("missingFields")).contains("First Name"));
        for(long eventId:List.of(1L,1L,2L)){
            assertEquals(200,controller.importEventParticipants(eventId,batch,"request",null,"test").getStatusCode().value());
        }
        assertEquals(2,contacts.size());assertEquals(4,links.size());assertEquals(1,addresses.size());
        for(Database contact:contacts){
            assertTrue(contact.getFirstName()==null||contact.getFirstName().isBlank());
            assertTrue(contact.getLastName()==null||contact.getLastName().isBlank());
            assertTrue((Boolean)ReflectionTestUtils.invokeMethod(new DatabaseController(),"isIncomplete",contact));
        }
        assertEquals("duplicate",previewRow(batch).get("status"));
    }

    @Test void unnamedInputPreservesKnownNamesAndLaterNamedInputCanFillAUniqueUnnamedProfile() throws Exception {
        Database known=oldContact("Alya","Demo","alya@example.invalid","081200001111, 081300002222");
        var personal=workbook(new String[]{"First Name","Last Name","Personal Email Address"},new String[]{"","","alya@example.invalid"});
        assertEquals(known.getId(),previewRow(personal).get("existingDatabaseId"));
        assertEquals(200,controller.importEventParticipants(1L,personal,"request",null,"test").getStatusCode().value());
        var phone=file(new String[]{"","","","+6281300002222",""});
        assertEquals(known.getId(),previewRow(phone).get("existingDatabaseId"));
        assertEquals(200,controller.importEventParticipants(2L,phone,"request",null,"test").getStatusCode().value());
        assertEquals("Alya",known.getFirstName());assertEquals("Demo",known.getLastName());
        var unnamed=file(new String[]{"","","new-person@example.invalid","081400003333",""});
        assertEquals(200,controller.importEventParticipants(1L,unnamed,"request",null,"test").getStatusCode().value());
        Database toEnrich=contacts.get(1);
        var named=file(new String[]{"Bima","Actual","new-person@example.invalid","+6281400003333",""});
        assertEquals(toEnrich.getId(),previewRow(named).get("existingDatabaseId"));
        assertEquals(200,controller.importEventParticipants(2L,named,"request",null,"test").getStatusCode().value());
        assertEquals(2,contacts.size());assertEquals(4,links.size());
        assertEquals("Bima",toEnrich.getFirstName());assertEquals("Actual",toEnrich.getLastName());
        assertEquals("duplicate",previewRow(named).get("status"));
    }

    @Test void unnamedContactAmbiguityAndMissingBothContactMethodsAreHeldBeforeWrites() throws Exception {
        oldContact("Alya","Demo","shared@example.invalid","081200001111");
        oldContact("Bima","Demo","shared@example.invalid","081300002222");
        var shared=file(new String[]{"","","shared@example.invalid","",""});
        assertTrue(previewRow(shared).get("issues").toString().contains("beberapa profil"));
        assertEquals(400,controller.importEventParticipants(1L,shared,"request",null,"test").getStatusCode().value());
        oldContact("","","shared@example.invalid","081200001111");
        for(String[] row:List.of(new String[]{"","","","+6281200001111",""},new String[]{"Real","Name","shared@example.invalid","",""})){
            var batch=file(row);assertTrue(previewRow(batch).get("issues").toString().contains("beberapa profil"));
            assertEquals(400,controller.importEventParticipants(1L,batch,"request",null,"test").getStatusCode().value());
        }
        var noContact=file(new String[]{"","","","","Employer A"});
        assertTrue(previewRow(noContact).get("issues").toString().contains("Isi minimal satu kontak"));
        assertEquals(400,controller.importEventParticipants(1L,noContact,"request",null,"test").getStatusCode().value());
        verify(databases,never()).save(any());verify(participants,never()).save(any());verify(emails,never()).save(any());verify(companies,never()).save(any());
    }


    @Test void unnamedRowsWithSeveralNamedOwnersInTheSameFileAreHeldRegardlessOfOrder() throws Exception {
        String[] alya={"Alya","Demo","shared@example.invalid","",""};
        String[] bima={"Bima","Demo","shared@example.invalid","",""};
        String[] unnamed={"","","shared@example.invalid","",""};
        for(boolean unnamedFirst:List.of(false,true)){
            var batch=unnamedFirst?file(unnamed,alya,bima):file(alya,bima,unnamed);
            Map<?,?> body=(Map<?,?>)controller.validateEventParticipantsImport(1L,batch,"request",null,"test").getBody();
            assertEquals(1,((Map<?,?>)body.get("summary")).get("errorCount"));
            var row=(Map<?,?>)((List<?>)body.get("rows")).get(unnamedFirst?0:2);
            assertTrue(row.get("issues").toString().contains("beberapa profil di file ini"));
            var saved = controller.importEventParticipants(1L,batch,"request",null,"test");
            assertEquals(200,saved.getStatusCode().value());
            assertEquals(2,((Map<?,?>)saved.getBody()).get("addedParticipants"));
            assertEquals(1,((Map<?,?>)saved.getBody()).get("skippedParticipants"));
            assertEquals(List.of("Alya", "Bima"), contacts.stream().map(Database::getFirstName).toList());
            contacts.clear(); addresses.clear(); links.clear();
        }
        for(var batch:List.of(file(alya,alya,unnamed),file(alya,bima))){
            Map<?,?> body=(Map<?,?>)controller.validateEventParticipantsImport(1L,batch,"request",null,"test").getBody();
            assertEquals(0,((Map<?,?>)body.get("summary")).get("errorCount"));
        }
        oldContact("Alya","Demo","shared@example.invalid","081200001111");
        var existingAndNew=file(bima,unnamed);
        var saved = (Map<?,?>)controller.importEventParticipants(1L,existingAndNew,"request",null,"test").getBody();
        assertEquals(1,saved.get("addedParticipants"));
        assertEquals(1,saved.get("skippedParticipants"));
        assertEquals("Bima",links.get(0).getDatabase().getFirstName());
        verify(companies,never()).save(any());
    }

    @Test void partialImportOnlyWritesEligibleRowsAndReportsEverySkippedExcelRow() throws Exception {
        var known = oldContact("Existing", "Profile", "kept@example.org", "081288880001");
        var data = workbook(new String[]{"First Name","Last Name","Personal Email Address","Mobile Phone","Company Name","Job Title"},
                new String[]{"Existing","Profile","kept@example.org","(+62) 6281288880001","","Developer"},
                new String[]{"New","Person","new@gmail.com","(+62) 6281111111111","",""},
                new String[]{"Other","Person","other@example.org","081288880001","Should never be created",""},
                new String[]{"No","Channel","bad@","123","",""},
                new String[]{"New","Person","NEW@gmail.com","","","Must not overwrite"},
                new String[]{"One","Owner","shared@example.org","","",""},
                new String[]{"Two","Owners","SHARED@example.org","","",""},
                new String[]{"Only","Phone","broken@","081288880002","",""});
        var preview = (Map<?,?>)controller.validateEventParticipantsImport(1L,data,"request","company","test").getBody();
        var summary = (Map<?,?>)preview.get("summary");
        assertEquals(3,summary.get("validCount"));
        assertEquals(4,summary.get("errorCount"));
        assertEquals(2,summary.get("conflictCount"));
        assertEquals(1,summary.get("duplicateCount"));
        var rows = (List<?>)preview.get("rows");
        assertEquals(true,((Map<?,?>)rows.get(0)).get("ignoredInvalidValues"));
        assertEquals("",((Map<?,?>)rows.get(1)).get("mobilePhone"));
        assertTrue(((Map<?,?>)rows.get(1)).get("missingFields").toString().contains("Mobile Phone"));
        assertNull(known.getJobTitle());
        verify(databases,never()).save(any());
        verify(participants,never()).save(any());
        var reply = controller.importEventParticipants(1L,data,"request","company","test",(String)preview.get("previewKey"));
        assertEquals(200,reply.getStatusCode().value());
        var saved = (Map<?,?>)reply.getBody();
        assertEquals(3, saved.get("addedParticipants"));
        assertEquals(5, saved.get("skippedParticipants"));
        var skipped = (List<?>) saved.get("skippedRows");
        assertEquals(List.of(4,5,6,7,8),skipped.stream().map(item -> ((Map<?,?>)item).get("rowNumber")).toList());
        for (var item : skipped) {
            var report = (Map<?,?>)item;
            var expected = (Map<?,?>) rows.get((Integer)report.get("rowNumber") - 2);
            assertEquals(expected.get("issues"),report.get("issues"));
            assertFalse(((List<?>)report.get("issues")).isEmpty());
        }
        assertEquals(3,contacts.size());
        assertEquals(3,links.size());
        assertEquals("081288880001",known.getMobilePhone());
        assertEquals("Developer",known.getJobTitle());
        assertNull(contacts.get(1).getMobilePhone());
        assertNull(contacts.get(1).getJobTitle());
        assertTrue((Boolean) ReflectionTestUtils.invokeMethod(new DatabaseController(),"isIncomplete",contacts.get(1)));
        assertEquals("081288880002",contacts.get(2).getMobilePhone());
        assertEquals(2, addresses.size());
        assertTrue(links.stream().allMatch(p -> "[Origin: Request]".equals(p.getNotes())));
        verify(companies,never()).save(any());
        verify(groups,never()).save(any());
    }

    @Test void changedOwnershipOrWrongPreviewCannotSilentlyAddOrUpdateAnyContact() throws Exception {
        var data=file(new String[]{"Unrelated","Person","first@example.org","",""},
                      new String[]{"Dana","Demo","dana@example.org","081299990001",""});
        var preview=(Map<?,?>)controller.validateEventParticipantsImport(1L,data,"request","company","test").getBody();
        String key=(String)preview.get("previewKey");
        assertEquals(64,key.length());
        assertEquals(409,controller.importEventParticipants(2L,data,"request","company","test",key).getStatusCode().value());
        assertEquals(409,controller.importEventParticipants(1L,data,"pre_event","company","test",key).getStatusCode().value());
        var different=file(new String[]{"Unrelated","Person","first@example.org","",""},
                           new String[]{"Dana","Demo","dana@example.org","081299990002",""});
        assertEquals(409,controller.importEventParticipants(1L,different,"request","company","test",key).getStatusCode().value());
        oldContact("Another","Owner","other@example.org","081299990001");
        assertEquals(409,controller.importEventParticipants(1L,data,"request","company","test",key).getStatusCode().value());
        assertTrue(links.isEmpty());
        verify(databases,never()).save(any());
        verify(emails,never()).save(any());
        verify(participants,never()).save(any());
    }

    @Test void malformedFirstOccurrenceDoesNotReservePersonAndHiddenPhoneConflictStillWins() throws Exception {
        oldContact("Another","Person","owner@example.org","081288880001");
        var batch = workbook(new String[]{"First Name","Personal Email Address","Mobile Phone","Job Title"},
                new String[]{"Bima","bima@example.org","","x".repeat(256)},
                new String[]{"Bima","bima@example.org","","Analyst"},
                new String[]{"Citra","citra@example.org","invalid, +6281288880001","Sales"});
        var preview=(Map<?,?>)controller.validateEventParticipantsImport(1L,batch,"request","company","test").getBody();
        var rows=(List<?>)preview.get("rows");
        assertEquals(List.of("error","valid","error"),rows.stream().map(r -> ((Map<?,?>)r).get("status")).toList());
        assertTrue(((Map<?,?>)rows.get(2)).get("issues").toString().contains("nama berbeda"));
        var result=(Map<?,?>)controller.importEventParticipants(1L,batch,"request","company","test",(String) preview.get("previewKey")).getBody();
        assertEquals(1,result.get("addedParticipants"));
        assertEquals("Analyst",links.get(0).getDatabase().getJobTitle());
    }

    private Map<?,?> previewRow(MockMultipartFile file){
        var response=controller.validateEventParticipantsImport(1L,file,"request",null,"test");assertEquals(200,response.getStatusCode().value());
        return (Map<?,?>)((List<?>)((Map<?,?>)response.getBody()).get("rows")).get(0);
    }
    private Database oldContact(String first,String last,String address,String phone){
        Database contact=Database.builder().id(ids.incrementAndGet()).firstName(first).lastName(last).mobilePhone(phone).isActive(true).build();
        DatabaseEmail email=DatabaseEmail.builder().id(ids.incrementAndGet()).database(contact).email(address).emailType("company").isCorporate(true).build();
        contact.setEmails(new ArrayList<>(List.of(email)));contacts.add(contact);addresses.add(email);return contact;
    }
    private static MockMultipartFile file(String[]...rows)throws Exception{return workbook(new String[]{"First Name","Last Name","Company Email Address","Mobile Phone","Company Name"},rows);}
    private static MockMultipartFile workbook(String[] headers,String[]...rows)throws Exception{
        try(var workbook=new XSSFWorkbook();var bytes=new ByteArrayOutputStream()){
            var sheet=workbook.createSheet("Anonymous import");var header=sheet.createRow(0);
            for(int column=0;column<headers.length;column++)header.createCell(column).setCellValue(headers[column]);
            for(int index=0;index<rows.length;index++){var row=sheet.createRow(index+1);for(int column=0;column<rows[index].length;column++)row.createCell(column).setCellValue(rows[index][column]);}
            workbook.write(bytes);return new MockMultipartFile("file","anonymous-event.xlsx","application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",bytes.toByteArray());
        }
    }
}
