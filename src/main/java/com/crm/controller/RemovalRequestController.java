package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.EventParticipant;
import com.crm.domain.RemovalReason;
import com.crm.domain.RemovalRequest;
import com.crm.domain.RemovalStatus;
import com.crm.domain.Role;
import com.crm.domain.AppUser;
import com.crm.repository.DatabaseRepository;
import com.crm.repository.EventParticipantRepository;
import com.crm.repository.RemovalRequestRepository;
import com.crm.service.SecurityHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/removal-requests")
public class RemovalRequestController {

    @Autowired
    private RemovalRequestRepository removalRequestRepository;

    @Autowired
    private DatabaseRepository databaseRepository;

    @Autowired
    private EventParticipantRepository eventParticipantRepository;

    @Autowired
    private SecurityHelper securityHelper;

    @GetMapping
    public ResponseEntity<?> getAllRemovalRequests(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized: Invalid session");
        }
        if (!securityHelper.hasRole(currentUser, Role.ADMIN)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN users can audit opt-out requests");
        }
        return ResponseEntity.ok(removalRequestRepository.findAll());
    }

    @PostMapping
    @Transactional
    public ResponseEntity<?> createRemovalRequest(
            @RequestBody RemovalRequestDto request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can request opt-outs");
        }

        Database database = databaseRepository.findById(request.getDatabaseId()).orElse(null);
        if (database == null) {
            return ResponseEntity.badRequest().body("Database record not found");
        }

        RemovalRequest removalRequest = RemovalRequest.builder()
                .database(database)
                .reason(request.getReason() != null ? RemovalReason.valueOf(request.getReason()) : RemovalReason.lainnya)
                .requestedBy(request.getRequestedBy())
                .sourceDb(request.getSourceDb())
                .notes(request.getNotes())
                .status(request.getStatus() != null ? RemovalStatus.valueOf(request.getStatus()) : RemovalStatus.pending)
                .build();

        RemovalRequest saved = removalRequestRepository.save(removalRequest);

        if (saved.getStatus() != RemovalStatus.rejected) {
            database.restrictContact();
            markParticipants(database.getId(), true);
        }

        return ResponseEntity.ok(saved);
    }

    @PutMapping("/{id}/status")
    @Transactional
    public ResponseEntity<?> updateStatus(
            @PathVariable Long id, 
            @RequestParam String status,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasRole(currentUser, Role.ADMIN)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN can approve/reject opt-outs");
        }

        return removalRequestRepository.findById(id).map(req -> {
            try {
                RemovalStatus newStatus = RemovalStatus.valueOf(status);
                if (req.getStatus() == newStatus) return ResponseEntity.ok(req);
                req.setStatus(newStatus);
                RemovalRequest saved = removalRequestRepository.save(req);
                Database contact = saved.getDatabase();
                if (contact != null) {
                    boolean removed = newStatus != RemovalStatus.rejected
                            || removalRequestRepository.existsByDatabaseIdAndStatusNot(contact.getId(), RemovalStatus.rejected);
                    if (removed) contact.restrictContact();
                    else if (!databaseRepository.hasContactRestriction(contact.getId())) contact.releaseContact();
                    markParticipants(contact.getId(), removed);
                }

                return ResponseEntity.ok(saved);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body("Invalid status");
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    private void markParticipants(Long databaseId, boolean removed) {
        final String marker = "[TAKEOUT]";
        for (EventParticipant participant : eventParticipantRepository.findByDatabaseId(databaseId)) {
            String notes = participant.getNotes();
            if (removed && (notes == null || !notes.startsWith(marker))) {
                participant.setNotes(marker + " " + (notes == null ? "" : notes));
            } else if (!removed && notes != null && notes.startsWith(marker)) {
                // Remove only the system prefix, keeping any text entered by the team.
                participant.setNotes(notes.substring(marker.length()).replaceFirst("^ ", ""));
            }
        }
    }

    @lombok.Data
    public static class RemovalRequestDto {
        private Long databaseId;
        private String reason;
        private String requestedBy;
        private String sourceDb;
        private String notes;
        private String status;
    }
}
