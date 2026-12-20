package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.FlagReason;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.FlagStatus;
import com.crm.domain.Role;
import com.crm.domain.AppUser;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.FlaggedIdentityRepository;
import com.crm.service.SecurityHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Isolation;

import java.util.HashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/api/flagged-identities")
@Transactional
public class FlaggedIdentityController {

    @Autowired
    private FlaggedIdentityRepository flaggedIdentityRepository;

    @Autowired
    private DatabaseRepository databaseRepository;

    @Autowired
    private SecurityHelper securityHelper;

    @Autowired
    private com.crm.repository.EventRepository eventRepository;

    @Autowired
    private com.crm.service.SuspiciousIdentityService suspiciousIdentityService;

    @GetMapping
    public ResponseEntity<?> getAllFlaggedIdentities(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        // Auto-link any unlinked FlaggedIdentity rows with existing Database contacts by subscriber phone digits or email
        List<FlaggedIdentity> allFlags = flaggedIdentityRepository.findAll();
        List<Database> allDbs = databaseRepository.findAll();
        boolean updatedAny = false;

        for (FlaggedIdentity flag : allFlags) {
            if (flag.getDatabase() == null && flag.getStatus() != FlagStatus.cleared) {
                String flagPhoneDigits = suspiciousIdentityService.extractSubscriberDigits(flag.getPhoneUsed());
                String flagEmail = flag.getEmailUsed() != null ? flag.getEmailUsed().trim().toLowerCase() : "";

                for (Database db : allDbs) {
                    if (!DatabaseDestination.isExact(db.getDatabaseDestination(), flagScope(flag))) continue;
                    boolean phoneMatch = false;
                    if (!flagPhoneDigits.isEmpty() && db.getMobilePhone() != null) {
                        String dbDigits = suspiciousIdentityService.extractSubscriberDigits(db.getMobilePhone());
                        if (!dbDigits.isEmpty() && dbDigits.equals(flagPhoneDigits)) {
                            phoneMatch = true;
                        }
                    }

                    boolean emailMatch = false;
                    if (!flagEmail.isEmpty() && db.getEmails() != null) {
                        emailMatch = db.getEmails().stream().anyMatch(e -> e.getEmail() != null && e.getEmail().trim().equalsIgnoreCase(flagEmail));
                    }

                    if (phoneMatch || emailMatch) {
                        flag.setDatabase(db);
                        flaggedIdentityRepository.save(flag);
                        if (flag.getStatus() == FlagStatus.confirmed) db.restrictContact();
                        updatedAny = true;
                        break;
                    }
                }
            }
        }

        if (updatedAny) {
            allFlags = flaggedIdentityRepository.findAll();
        }

        return ResponseEntity.ok(allFlags);
    }

    @GetMapping("/snapshot")
    @Transactional(readOnly = true)
    public ResponseEntity<?> getFlaggedIdentitySnapshot(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (securityHelper.getAuthenticatedUser(authHeader) == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        return ResponseEntity.ok(flaggedIdentityRepository.findSnapshot());
    }

    @GetMapping("/list")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<?> getFlaggedIdentitiesList(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String flagReason,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "10") Integer size,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        int safePage = page == null || page < 1 ? 1 : page;
        int safeSize = size == null || size < 1 ? 10 : Math.min(size, 100);

        var ids = flaggedIdentityRepository.pageIds(normalize(search), filter(status), filter(flagReason),
                PageRequest.of(safePage - 1, safeSize));
        var counts = new HashMap<String, Long>();
        counts.put("all", 0L);
        for (FlagStatus choice : FlagStatus.values()) counts.put(choice.name(), 0L);
        for (var row : flaggedIdentityRepository.statusCounts()) {
            counts.merge("all", row.amount(), Long::sum);
            if (row.status() != null) counts.put(row.status().name(), row.amount());
        }
        return ResponseEntity.ok(Map.of(
                "items", ids.isEmpty() ? List.of() : flaggedIdentityRepository.pageDetails(ids.getContent()),
                "page", safePage, "size", safeSize, "total", ids.getTotalElements(),
                "totalPages", Math.max(1, ids.getTotalPages()),
                "counts", counts, "filterOptions", filterOptions()
        ));
    }

    @GetMapping("/profiles")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<?> profileChoices(
            @RequestParam(defaultValue = "") String search, @RequestParam(defaultValue = "1") int page,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser user = securityHelper.getAuthenticatedUser(authHeader);
        if (user == null) return ResponseEntity.status(401).build();
        if (!securityHelper.hasAnyRole(user, Role.ADMIN, Role.MANAGER)) return ResponseEntity.status(403).build();

        var ids = databaseRepository.searchFlagProfileIds(normalize(search), PageRequest.of(Math.max(1, page) - 1, 25));
        var contacts = ids.isEmpty() ? Map.<Long, Database>of()
                : databaseRepository.findSearchDetailsByIdIn(ids.getContent()).stream()
                        .collect(Collectors.toMap(Database::getId, Function.identity(), (a, b) -> a));
        return ResponseEntity.ok(Map.of("items", ids.getContent().stream().map(contacts::get).toList(),
                "page", ids.getNumber() + 1, "totalPages", ids.getTotalPages(), "total", ids.getTotalElements()));
    }

    @GetMapping("/filter-options")
    @Transactional(readOnly = true)
    public ResponseEntity<?> getFlaggedIdentityFilterOptions(
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        return ResponseEntity.ok(filterOptions());
    }

    private Map<String, List<String>> filterOptions() {
        return Map.of("statuses", Arrays.stream(FlagStatus.values()).map(Enum::name).toList(),
                "flagReasons", Arrays.stream(FlagReason.values()).map(Enum::name).toList());
    }

    @PostMapping
    public ResponseEntity<?> createFlaggedIdentity(
            @RequestBody FlaggedIdentity flaggedIdentity,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can manually flag identities");
        }

        if (flaggedIdentity.getId() != null) return ResponseEntity.badRequest().body("Create flag must not include an existing flag ID.");
        if (flaggedIdentity.getDatabase() != null) {
            Database supplied = databaseRepository.findById(flaggedIdentity.getDatabase().getId()).orElse(null);
            if (supplied == null) return ResponseEntity.badRequest().body("Database not found");
            flaggedIdentity.setDatabase(supplied);
        }
        if (flaggedIdentity.getEvent() != null) {
            com.crm.domain.Event event = eventRepository.findById(flaggedIdentity.getEvent().getId()).orElse(null);
            if (event == null) return ResponseEntity.badRequest().body("Event not found");
            flaggedIdentity.setEvent(event);
        }
        DatabaseDestination selected = flagScope(flaggedIdentity);
        if (selected == DatabaseDestination.BOTH || flaggedIdentity.getEvent() != null
                && !DatabaseDestination.isExact(flaggedIdentity.getEvent().getSyncDestination(), selected)) {
            return ResponseEntity.badRequest().body("Flag event and profile must belong to the same database.");
        }
        if (flaggedIdentity.getLinkedFlag() != null) {
            FlaggedIdentity linked = flaggedIdentityRepository.findById(flaggedIdentity.getLinkedFlag().getId()).orElse(null);
            if (linked == null || !DatabaseDestination.isExact(flagScope(linked), selected)) return ResponseEntity.badRequest().body("Linked flag belongs to another database.");
            flaggedIdentity.setLinkedFlag(linked);
        }
        // Auto-match unlinked database record if database is not set
        if (flaggedIdentity.getDatabase() == null) {
            String flagPhoneDigits = suspiciousIdentityService.extractSubscriberDigits(flaggedIdentity.getPhoneUsed());
            String flagEmail = flaggedIdentity.getEmailUsed() != null ? flaggedIdentity.getEmailUsed().trim().toLowerCase() : "";

            for (Database db : databaseRepository.findAll()) {
                if (!DatabaseDestination.isExact(db.getDatabaseDestination(), selected)) continue;
                boolean phoneMatch = false;
                if (!flagPhoneDigits.isEmpty() && db.getMobilePhone() != null) {
                    String dbDigits = suspiciousIdentityService.extractSubscriberDigits(db.getMobilePhone());
                    if (!dbDigits.isEmpty() && dbDigits.equals(flagPhoneDigits)) {
                        phoneMatch = true;
                    }
                }

                boolean emailMatch = false;
                if (!flagEmail.isEmpty() && db.getEmails() != null) {
                    emailMatch = db.getEmails().stream().anyMatch(e -> e.getEmail() != null && e.getEmail().trim().equalsIgnoreCase(flagEmail));
                }

                if (phoneMatch || emailMatch) {
                    flaggedIdentity.setDatabase(db);
                    break;
                }
            }
        }

        // Save FlaggedIdentity
        FlaggedIdentity saved = flaggedIdentityRepository.save(flaggedIdentity);

        if (saved.getDatabase() != null && saved.getStatus() == FlagStatus.confirmed) {
            saved.getDatabase().restrictContact();
        }
        return ResponseEntity.ok(saved);
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> updateFlaggedIdentity(
            @PathVariable Long id, 
            @RequestBody FlaggedIdentity details,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can edit flagged identities status");
        }

        return flaggedIdentityRepository.findById(id).map(existing -> {
            Database oldDatabase = existing.getDatabase();
            boolean wasConfirmed = existing.getStatus() == FlagStatus.confirmed;
            DatabaseDestination originalKind = flagScope(existing);
            Database requestedDatabase = details.getDatabase() == null ? null : databaseRepository.findById(details.getDatabase().getId()).orElse(null);
            if (details.getDatabase() != null && requestedDatabase == null) return ResponseEntity.badRequest().body("Database not found");
            com.crm.domain.Event requestedEvent = details.getEvent() == null ? null : eventRepository.findById(details.getEvent().getId()).orElse(null);
            if (details.getEvent() != null && requestedEvent == null) return ResponseEntity.badRequest().body("Event not found");
            DatabaseDestination requestedKind = requestedDatabase != null ? DatabaseDestination.effective(requestedDatabase.getDatabaseDestination())
                    : requestedEvent != null ? DatabaseDestination.effective(requestedEvent.getSyncDestination()) : DatabaseDestination.COMPANY;
            if (!DatabaseDestination.isExact(requestedKind, originalKind) || requestedEvent != null
                    && !DatabaseDestination.isExact(requestedEvent.getSyncDestination(), requestedKind)) {
                return ResponseEntity.status(409).body("Flags cannot move between Company and Participant databases.");
            }
            if (details.getLinkedFlag() != null) {
                FlaggedIdentity linked = flaggedIdentityRepository.findById(details.getLinkedFlag().getId()).orElse(null);
                if (linked == null || !DatabaseDestination.isExact(flagScope(linked), originalKind)) return ResponseEntity.badRequest().body("Linked flag belongs to another database.");
            }
            existing.setNameUsed(details.getNameUsed());
            existing.setEmailUsed(details.getEmailUsed());
            existing.setPhoneUsed(details.getPhoneUsed());
            existing.setFlagReason(details.getFlagReason());
            existing.setEvidenceNotes(details.getEvidenceNotes());
            existing.setStatus(details.getStatus());

            Database newDatabase = null;
            if (details.getDatabase() != null && details.getDatabase().getId() != null) {
                newDatabase = requestedDatabase;
                existing.setDatabase(newDatabase);
            } else {
                existing.setDatabase(null);
            }

            if (details.getEvent() != null) {
                existing.setEvent(requestedEvent);
            } else {
                existing.setEvent(null);
            }

            FlaggedIdentity saved = flaggedIdentityRepository.save(existing);

            boolean confirmed = saved.getStatus() == FlagStatus.confirmed;
            boolean moved = oldDatabase != null && (newDatabase == null || !oldDatabase.getId().equals(newDatabase.getId()));
            if (confirmed && newDatabase != null && (!wasConfirmed || oldDatabase == null || moved)) {
                newDatabase.restrictContact();
            }
            if (wasConfirmed && oldDatabase != null && (!confirmed || moved)) releaseIfAllowed(oldDatabase);

            return ResponseEntity.ok(saved);
        }).orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteFlaggedIdentity(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can delete flagged records");
        }

        return flaggedIdentityRepository.findById(id).map(flag -> {
            Database database = flag.getDatabase();
            flaggedIdentityRepository.delete(flag);

            if (database != null && flag.getStatus() == FlagStatus.confirmed) releaseIfAllowed(database);

            return ResponseEntity.noContent().build();
        }).orElse(ResponseEntity.notFound().build());
    }

    private void releaseIfAllowed(Database contact) {
        // A flag never grants client approval or overrides another restriction.
        if (contact.getDatabaseDestination() != DatabaseDestination.BOTH
                && !databaseRepository.hasContactRestriction(contact.getId())) {
            contact.releaseContact();
        }
    }

    private String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private String filter(String value) {
        String normalized = normalize(value);
        return "all".equals(normalized) ? "" : normalized;
    }

    private DatabaseDestination flagScope(FlaggedIdentity flag) {
        return DatabaseDestination.effective(flag.getDatabase() != null ? flag.getDatabase().getDatabaseDestination()
                : flag.getEvent() != null ? flag.getEvent().getSyncDestination() : DatabaseDestination.COMPANY);
    }
}
