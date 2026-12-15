package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.repository.DatabaseRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.jpa.HibernateHints;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Scan the destination once, then hydrate only contacts that can affect the workbook. */
@Component
public class ExcelContactReader {
    private static final int BATCH_SIZE = 256;
    private final EntityManager em;
    private final DatabaseRepository databases;

    public ExcelContactReader(EntityManager em, DatabaseRepository databases) {
        this.em = em;
        this.databases = databases;
    }

    public record Identity(Long id, String firstName, String lastName, String mobile, String normalized, String email) {}

    Stream<Identity> identities(DatabaseDestination destination) {
        return em.createQuery("""
                select d.id, d.firstName, d.lastName, d.mobilePhone, d.normalizedPhone, email.email
                from Database d left join d.emails email
                where d.databaseDestination = :destination order by d.id
                """, Identity.class).setParameter("destination", destination)
                .setHint(HibernateHints.HINT_FETCH_SIZE, BATCH_SIZE).getResultStream();
    }

    @Transactional(readOnly = true, noRollbackFor = IllegalArgumentException.class)
    public List<Database> read(DatabaseDestination destination, Predicate<Identity> matches) {
        Set<Long> candidates = new LinkedHashSet<>();
        try (var rows = identities(destination)) {
            rows.filter(row -> !candidates.contains(row.id()) && matches.test(row))
                    .forEach(row -> candidates.add(row.id()));
        }
        // Keep the original ID order for ambiguous targets and conflict messages.
        List<Long> ids = new ArrayList<>(candidates);
        List<Database> result = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            List<Long> batch = ids.subList(i, Math.min(i + BATCH_SIZE, ids.size()));
            Map<Long, Database> contacts = new HashMap<>();
            for (Database contact : databases.findSearchDetailsByIdIn(batch)) contacts.put(contact.getId(), contact);
            for (Long id : batch) {
                Database contact = contacts.get(id);
                if (contact == null || !DatabaseDestination.isExact(contact.getDatabaseDestination(), destination)) {
                    throw new IllegalArgumentException("Kontak berubah. Preview ulang sebelum import.");
                }
                result.add(contact);
            }
        }
        return result;
    }
}
