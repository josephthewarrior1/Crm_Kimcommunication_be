package com.crm.service;

import com.crm.domain.*;
import com.crm.repository.DatabaseRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.mockito.Mockito.*;

/** Simulate the two cursor results while exercising candidate filtering and managed reloading. */
final class EmsReaderFixture {
    static void use(EmsService service, DatabaseRepository databases, List<Database> contacts) {
        ReflectionTestUtils.setField(service, "emsContacts", new EmsContactReader(null, databases) {
            @Override Stream<Key> companyKeys() {
                return contacts.stream().filter(c -> DatabaseDestination.isExact(c.getDatabaseDestination(), DatabaseDestination.COMPANY))
                        .flatMap(c -> {
                            String phone = c.getMobilePhone(), normalized = c.getNormalizedPhone();
                            if (phone == null && normalized == null) return Stream.empty();
                            if (c.getEmails() == null || c.getEmails().isEmpty()) return Stream.of(new Key(phone, normalized, null));
                            return c.getEmails().stream().map(e -> new Key(phone, normalized, e.getEmail()));
                        });
            }

            @Override void scan(DatabaseDestination destination, Consumer<Database> visit) {
                contacts.stream().filter(c -> DatabaseDestination.isExact(c.getDatabaseDestination(), destination)).forEach(visit);
            }
        });
        when(databases.findSearchDetailsByIdIn(anyList())).thenAnswer(call -> {
            List<Long> ids = call.getArgument(0);
            return contacts.stream().filter(c -> ids.contains(c.getId())).toList();
        });
    }
}
