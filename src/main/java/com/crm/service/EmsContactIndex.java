package com.crm.service;

import com.crm.domain.Database;
import com.crm.domain.DatabaseEmail;
import com.crm.util.ContactPhone;

import java.util.*;

/** Read-only candidate lookup for one sync plan, after filtering by destination. */
final class EmsContactIndex {
    private final List<Database> contacts;
    private final Map<String, List<Integer>> byEmail = new HashMap<>();
    private final Map<String, List<Integer>> byPhone = new HashMap<>();
    // The personal and shared-mailbox checks use equalsIgnoreCase, which differs
    // from lowercasing with Locale.ROOT for some Unicode addresses.
    private final Map<String, List<Database>> byEmailIgnoringCase = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Set<String> companyAddresses = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    EmsContactIndex(List<Database> contacts) {
        this.contacts = contacts;
        for (int position = 0; position < contacts.size(); position++) {
            Database contact = contacts.get(position);
            for (String number : storedNumbers(contact)) {
                byPhone.computeIfAbsent(number, ignored -> new ArrayList<>(1)).add(position);
            }
            if (contact.getEmails() == null) continue;
            for (DatabaseEmail address : contact.getEmails()) {
                if (address == null) continue;
                String raw = Objects.toString(address.getEmail(), "");
                if ("company".equalsIgnoreCase(address.getEmailType())) companyAddresses.add(raw);
                String trimmed = raw.trim();
                if (trimmed.isBlank()) continue;
                byEmail.computeIfAbsent(trimmed.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>(1)).add(position);
                byEmailIgnoringCase.computeIfAbsent(trimmed, ignored -> new ArrayList<>(1)).add(contact);
            }
        }
    }

    List<Database> candidates(String normalizedEmail, Set<String> numbers) {
        // Union by position so multiple matching keys yield one row, in the original
        // repository order, even if two different rows share the same database ID.
        Set<Integer> positions = new TreeSet<>(byEmail.getOrDefault(normalizedEmail, List.of()));
        for (String number : numbers) positions.addAll(byPhone.getOrDefault(number, List.of()));
        return positions.stream().map(contacts::get).toList();
    }

    List<Database> emailOwnersIgnoringCase(String email) {
        return byEmailIgnoringCase.getOrDefault(email, List.of());
    }

    boolean hasCompanyAddress(String email) {
        return companyAddresses.contains(email);
    }

    static Set<String> storedNumbers(Database contact) {
        return storedNumbers(contact.getMobilePhone(), contact.getNormalizedPhone());
    }

    static Set<String> storedNumbers(String mobile, String normalized) {
        Set<String> stored = ContactPhone.normalizedNumbers(mobile);
        stored.addAll(ContactPhone.normalizedNumbers(normalized));
        return stored;
    }
}
