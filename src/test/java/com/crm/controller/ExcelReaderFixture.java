package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.stream.Stream;

import static org.mockito.Mockito.*;

final class ExcelReaderFixture {
    static void install(EventController controller, DatabaseRepository databases, EventParticipantRepository participants) {
        record Link(Long getDatabaseId, Long getParticipantId) implements EventParticipantRepository.ImportLink {}
        install(controller, databases);
        when(participants.findImportLinks(anyLong())).thenAnswer(call ->
                participants.findByEventId(call.getArgument(0)).stream()
                        .map(p -> new Link(p.getDatabase().getId(), p.getId())).toList());
    }

    static ExcelContactReader install(Object controller, DatabaseRepository databases) {
        var reader = spy(new ExcelContactReader(null, databases));
        doAnswer(call -> databases.findAll().stream()
                .filter(contact -> DatabaseDestination.isExact(contact.getDatabaseDestination(), call.getArgument(0)))
                .flatMap(ExcelReaderFixture::keys)).when(reader).identities(any());
        when(databases.findSearchDetailsByIdIn(anyList())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            return databases.findAll().stream().filter(contact -> ids.contains(contact.getId())).toList();
        });
        ReflectionTestUtils.setField(controller, "excelContacts", reader);
        return reader;
    }

    private static Stream<ExcelContactReader.Identity> keys(Database contact) {
        Stream<String> emails = contact.getEmails() == null || contact.getEmails().isEmpty() ? Stream.of((String) null)
                : contact.getEmails().stream().map(email -> email.getEmail());
        return emails.map(address -> new ExcelContactReader.Identity(contact.getId(), contact.getFirstName(),
                contact.getLastName(), contact.getMobilePhone(), contact.getNormalizedPhone(), address));
    }
}
