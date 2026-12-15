package com.crm.service;

import com.crm.domain.*;
import com.crm.repository.DatabaseRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.jpa.HibernateHints;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** Stream the preview snapshot as scalars. Only potential matches should enter the persistence context. */
@Component
public class EmsContactReader {
    private static final int BATCH_SIZE = 256;
    private final EntityManager em;
    private final DatabaseRepository databases;

    public EmsContactReader(EntityManager em, DatabaseRepository databases) {
        this.em = em;
        this.databases = databases;
    }

    @Transactional(readOnly = true)
    public EmsContactIndex read(DatabaseDestination destination, Set<String> emails, Set<String> phones,
                                EmsPreviewDigest digest) {
        Set<String> ignoreCase = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        ignoreCase.addAll(emails);
        // A selected company profile can share an old number with another owner even when
        // that number is absent from EMS. Discover the one-hop aliases before the ordered scan.
        Set<String> related = new HashSet<>();
        if (destination == DatabaseDestination.COMPANY && (!emails.isEmpty() || !phones.isEmpty())) {
            try (var keys = companyKeys()) {
                keys.forEach(key -> {
                    Set<String> numbers = EmsContactIndex.storedNumbers(key.phone(), key.normalized());
                    if (emailMatches(key.email(), emails, ignoreCase) || !Collections.disjoint(phones, numbers)) {
                        related.addAll(numbers);
                    }
                });
            }
        }
        Map<Long, List<?>> candidates = new LinkedHashMap<>();
        scan(destination, contact -> {
            List<?> snapshot = state(contact);
            digest.contact(snapshot);
            if (emails.isEmpty() && phones.isEmpty()) return;
            Set<String> stored = EmsContactIndex.storedNumbers(contact);
            boolean direct = !Collections.disjoint(phones, stored) || contact.getEmails() != null
                    && contact.getEmails().stream().filter(Objects::nonNull)
                    .anyMatch(address -> emailMatches(address.getEmail(), emails, ignoreCase));
            if (direct && destination == DatabaseDestination.COMPANY && !related.containsAll(stored)) {
                throw changed();
            }
            if (direct || !Collections.disjoint(related, stored)) candidates.put(contact.getId(), snapshot);
        });

        // Re-read managed entities for writes, rejecting an intervening edit rather than
        // ever saving a partial projection. Restore scan order after the IN query.
        List<Long> ids = new ArrayList<>(candidates.keySet());
        List<Database> contacts = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            List<Long> batch = ids.subList(i, Math.min(i + BATCH_SIZE, ids.size()));
            Map<Long, Database> found = new HashMap<>();
            for (Database contact : databases.findSearchDetailsByIdIn(batch)) found.put(contact.getId(), contact);
            for (Long id : batch) {
                Database contact = found.get(id);
                if (contact == null || !candidates.remove(id).equals(state(contact))) throw changed();
                contacts.add(contact);
            }
        }
        return new EmsContactIndex(contacts);
    }

    private static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Data atau tujuan sync berubah. Preview ulang sebelum melanjutkan.");
    }

    private static boolean emailMatches(String raw, Set<String> emails, Set<String> ignoreCase) {
        String trimmed = Objects.toString(raw, "").trim();
        return emails.contains(trimmed.toLowerCase(Locale.ROOT)) || ignoreCase.contains(trimmed);
    }

    public record Key(String phone, String normalized, String email) {}

    Stream<Key> companyKeys() {
        return em.createQuery("""
                select d.mobilePhone, d.normalizedPhone, email.email
                from Database d left join d.emails email
                where (d.databaseDestination = com.crm.domain.DatabaseDestination.COMPANY or d.databaseDestination is null)
                  and (d.mobilePhone is not null or d.normalizedPhone is not null)
                """, Key.class).setHint(HibernateHints.HINT_FETCH_SIZE, BATCH_SIZE).getResultStream();
    }

    void scan(DatabaseDestination destination, Consumer<Database> visit) {
        try (Stream<Row> rows = em.createQuery("""
                select d.id, d.updatedAt, d.databaseDestination, d.isActive, d.firstName, d.lastName,
                       d.mobilePhone, d.normalizedPhone, company.id, company.name, d.institutionName,
                       d.salutation, d.positionLevel, d.specialityDivision, d.jobTitle, d.organizationGroupName,
                       d.organizationBrandName, d.organizationAddress, d.organizationOfficePhone, d.organizationIndustry,
                       d.organizationSizeRevenue, d.organizationSizeEmployee, d.organizationBranchName,
                       d.organizationPostalCode, d.organizationWebsite, email.id, email.email, email.emailType,
                       email.isCorporate, email.isPrimary
                from Database d left join d.company company left join d.emails email
                where d.databaseDestination = :destination or (d.databaseDestination is null and :legacy = true)
                order by d.id
                """, Row.class)
                .setParameter("destination", destination)
                .setParameter("legacy", destination == DatabaseDestination.COMPANY)
                .setHint(HibernateHints.HINT_FETCH_SIZE, BATCH_SIZE).getResultStream()) {
            Iterator<Row> iterator = rows.iterator();
            Database current = null;
            while (iterator.hasNext()) {
                Row row = iterator.next();
                if (current == null || !current.getId().equals(row.id())) {
                    if (current != null) visit.accept(current);
                    current = row.contact();
                }
                if (row.emailId() != null) current.getEmails().add(DatabaseEmail.builder().id(row.emailId())
                        .email(row.email()).emailType(row.emailType()).isCorporate(row.corporate()).isPrimary(row.primary()).build());
            }
            if (current != null) visit.accept(current);
        }
    }

    public record Row(Long id, LocalDateTime updated, DatabaseDestination destination, Boolean active, String first, String last,
               String mobile, String normalized, Long companyId, String companyName, String institution,
               String salutation, PositionLevel position, String division, String jobTitle, String groupName,
               String brand, String address, String officePhone, String industry, String revenue, String employee,
               String branch, String postalCode, String website, Long emailId, String email, String emailType,
               Boolean corporate, Boolean primary) {
        Database contact() {
            return Database.builder().id(id).updatedAt(updated).databaseDestination(destination).isActive(active)
                    .firstName(first).lastName(last).mobilePhone(mobile).normalizedPhone(normalized)
                    .company(companyId == null ? null : Company.builder().id(companyId).name(companyName).build())
                    .institutionName(institution).salutation(salutation).positionLevel(position)
                    .specialityDivision(division).jobTitle(jobTitle).organizationGroupName(groupName)
                    .organizationBrandName(brand).organizationAddress(address).organizationOfficePhone(officePhone)
                    .organizationIndustry(industry).organizationSizeRevenue(revenue).organizationSizeEmployee(employee)
                    .organizationBranchName(branch).organizationPostalCode(postalCode).organizationWebsite(website)
                    .emails(new ArrayList<>()).build();
        }
    }

    static List<?> state(Database contact) {
        return Arrays.asList(contact.getId(), contact.getUpdatedAt(), contact.getDatabaseDestination(), contact.getIsActive(),
                contact.getFirstName(), contact.getLastName(), contact.getMobilePhone(), contact.getNormalizedPhone(),
                contact.getCompany() == null ? null : contact.getCompany().getId(),
                contact.getCompany() == null ? null : contact.getCompany().getName(),
                contact.getInstitutionName(), contact.getSalutation(), contact.getPositionLevel(), contact.getSpecialityDivision(),
                contact.getJobTitle(), contact.getOrganizationGroupName(), contact.getOrganizationBrandName(),
                contact.getOrganizationAddress(), contact.getOrganizationOfficePhone(), contact.getOrganizationIndustry(),
                contact.getOrganizationSizeRevenue(), contact.getOrganizationSizeEmployee(), contact.getOrganizationBranchName(),
                contact.getOrganizationPostalCode(), contact.getOrganizationWebsite(),
                contact.getEmails() == null ? List.of() : contact.getEmails().stream().filter(Objects::nonNull)
                        .map(email -> Arrays.asList(email.getId(), Objects.toString(email.getEmail(), ""), email.getEmailType(),
                                email.getIsCorporate(), email.getIsPrimary()))
                        .sorted(Comparator.comparing(Objects::toString)).toList());
    }
}
