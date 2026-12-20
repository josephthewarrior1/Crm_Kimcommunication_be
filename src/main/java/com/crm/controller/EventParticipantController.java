package com.crm.controller;

import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.AuditLogService;
import com.crm.service.EmsIdentityReview;
import com.crm.service.SecurityHelper;
import com.crm.util.EventApprovalPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/event-participants")
public class EventParticipantController {
    private static final Pattern PIC_PATTERN = Pattern.compile("\\[PIC:([^\\[\\]\\r\\n]*)\\]", Pattern.CASE_INSENSITIVE);

    @Autowired
    private EventParticipantRepository eventParticipantRepository;

    @Autowired
    private com.crm.integration.SourceRegistrationTimeReader sourceRegistrationTimes;

    @Autowired
    private EventRepository eventRepository;

    @Autowired
    private DatabaseRepository databaseRepository;

    @Autowired
    private EventParticipantActivityRepository eventParticipantActivityRepository;

    @Autowired
    private SecurityHelper securityHelper;

    @Autowired private com.crm.service.EventColumnService eventColumns;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private UserRepository userRepository;

    @GetMapping
    public ResponseEntity<?> getAllEventParticipants(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (isViewer(currentUser)) {
            var visible=eventParticipantRepository.findAll().stream()
                    .filter(participant -> participant.getEvent() != null
                            && currentUser.getAllowedEventIds().contains(participant.getEvent().getId()))
                    .toList();
            if(sourceRegistrationTimes!=null)sourceRegistrationTimes.enrich(visible);
            Map<Long, Set<String>> byEvent = new LinkedHashMap<>();
            return ResponseEntity.ok(visible.stream().map(row -> eventColumns.visible(row,
                    byEvent.computeIfAbsent(row.getEvent().getId(), id -> eventColumns.hidden(currentUser.getId(), id)))).toList());
        }
        var visible=eventParticipantRepository.findAll();
        if(sourceRegistrationTimes!=null)sourceRegistrationTimes.enrich(visible);
        return ResponseEntity.ok(visible);
    }

    @PostMapping
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<?> createEventParticipant(
            @RequestBody EventParticipantRequest request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can add event participants");
        }

        Event event = eventRepository.findForSyncById(request.getEventId()).orElse(null);
        if (event == null) {
            return ResponseEntity.badRequest().body("Event not found");
        }

        if (!securityHelper.hasRole(currentUser, Role.ADMIN)
                && (currentUser.getAllowedEventIds() == null || !currentUser.getAllowedEventIds().contains(event.getId()))) {
            return ResponseEntity.status(403).body("Forbidden: You don't have access to this event");
        }
        if (event.getSyncDestination() != DatabaseDestination.COMPANY && event.getSyncDestination() != DatabaseDestination.PARTICIPANT) {
            return ResponseEntity.status(409).body("Tipe event belum dipilih. Pilih Korporat atau Peserta melalui Edit Event terlebih dahulu.");
        }
        if (request.getPreEventApprovalStatus() != null && !isValidConfirmationStatus(request.getPreEventApprovalStatus())) {
            return ResponseEntity.badRequest().body("Invalid preEventApprovalStatus");
        }
        List<Long> databasesToProcess = new ArrayList<>();
        if (request.getDatabaseIds() != null && !request.getDatabaseIds().isEmpty()) {
            databasesToProcess.addAll(request.getDatabaseIds());
        } else if (request.getDatabaseId() != null) {
            databasesToProcess.add(request.getDatabaseId());
        }

        if (databasesToProcess.isEmpty() || databasesToProcess.contains(null)) {
            return ResponseEntity.badRequest().body("No Database IDs provided");
        }

        // The event is already locked. Read and validate *all* batches before the first insert.
        List<Long> ids = databasesToProcess.stream().distinct().toList();
        Map<Long, Database> profiles = new LinkedHashMap<>();
        Set<Long> existing = new HashSet<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> batch = ids.subList(i, Math.min(i + 500, ids.size()));
            databaseRepository.findSearchDetailsByIdIn(batch).forEach(db -> profiles.put(db.getId(), db));
            existing.addAll(eventParticipantRepository.findExistingContactIds(event.getId(), batch));
        }
        List<Database> selectedDatabases = new ArrayList<>();
        for (Long databaseId : ids) {
            Database database = profiles.get(databaseId);
            if (database == null) continue;
            if (!DatabaseDestination.isExact(database.getDatabaseDestination(), event.getSyncDestination())) {
                return ResponseEntity.status(409).body("Jenis data kontak harus sama dengan jenis data event. Pilih profil dari database tujuan event.");
            }
            if (Boolean.FALSE.equals(database.getIsActive())) return ResponseEntity.badRequest().body("Kontak nonaktif; tinjau profil sebelum menambahkan ke event.");
            if (!existing.contains(databaseId)) selectedDatabases.add(database);
        }
        List<EventParticipant> savedParticipants = new ArrayList<>();
        for (Database database : selectedDatabases) {
            EventParticipant eventParticipant = EventParticipant.builder()
                    .event(event)
                    .database(database)
                    .participantStatus(request.getParticipantStatus() != null ? ParticipantStatus.valueOf(request.getParticipantStatus()) : ParticipantStatus.white)
                    .attendanceStatus(request.getAttendanceStatus() != null ? AttendanceStatus.valueOf(request.getAttendanceStatus()) : AttendanceStatus.registered)
                    .confirmationStatus(request.getConfirmationStatus() != null ? request.getConfirmationStatus() : "pending")
                    .preEventApprovalStatus(request.getPreEventApprovalStatus() != null ? request.getPreEventApprovalStatus() : "pending")
                    .notes(EventApprovalPolicy.isEmsManaged(event)
                            ? setPreEventApprovalStatus(request.getNotes(), request.getPreEventApprovalStatus()) : request.getNotes())
                    .build();
            savedParticipants.add(eventParticipantRepository.save(eventParticipant));
        }

        if (!savedParticipants.isEmpty()) {
            EmsIdentityReview.refresh(eventParticipantRepository, event.getId());
            String eventName = event.getName() == null ? "Tanpa Nama Event" : event.getName();
            String description = savedParticipants.size() == 1
                    ? "Menambahkan 1 peserta ke event '" + eventName + "': " + participantDisplayName(savedParticipants.get(0))
                    : "Menambahkan " + savedParticipants.size() + " peserta ke event '" + eventName + "'";
            auditLogService.recordUserAction(
                    currentUser,
                    "EVENT_PARTICIPANT",
                    "CREATE",
                    event.getId(),
                    eventName,
                    description
            );
        }

        // The web picker refreshes the event after saving. Avoid returning the entire directory to it.
        if (request.isSummaryOnly()) {
            return ResponseEntity.ok(Map.of("added", savedParticipants.size(), "skipped", ids.size() - savedParticipants.size()));
        }
        return ResponseEntity.ok(savedParticipants);
    }

    @PutMapping("/{id}/status")
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<?> updateStatus(
            @PathVariable Long id,
            @RequestParam(required = false) String participantStatus,
            @RequestParam(required = false) String attendanceStatus,
            @RequestParam(required = false) String notes,
            @RequestParam(required = false) String participantCategory,
            @RequestParam(required = false) String callStatus,
            @RequestParam(required = false) String emailStatus,
            @RequestParam(required = false) String whatsappStatus,
            @RequestParam(required = false) String meetingStatus,
            @RequestParam(required = false) String businessChallenges,
            @RequestParam(required = false) String projectInfo,
            @RequestParam(required = false) String timeline,
            @RequestParam(required = false) String reminderH7,
            @RequestParam(required = false) String reminderH3,
            @RequestParam(required = false) String reminderH1,
            @RequestParam(required = false) String reminderHariH,
            @RequestParam(required = false) String confirmationStatus,
            @RequestParam(required = false) String preEventApprovalStatus,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        return eventParticipantRepository.findById(id).map(participant -> {
            Map<String, String> beforeValues = captureParticipantState(participant);
            // Client decisions belong to the event. PIC ownership still applies to staff actions.
            Set<String> clientHidden = null;
            if (isViewer(currentUser)) {
                if (!canAccessEvent(currentUser, participant)) {
                    return ResponseEntity.status(403).body("Forbidden: Viewer cannot update this event");
                }
                if (!hasOnlyConfirmationStatus(participantStatus, attendanceStatus, notes, participantCategory,
                        callStatus, emailStatus, whatsappStatus, meetingStatus, businessChallenges, projectInfo,
                        timeline, reminderH7, reminderH3, reminderH1, reminderHariH, confirmationStatus, preEventApprovalStatus)) {
                    return ResponseEntity.status(403).body("Forbidden: Viewer can only update confirmation status");
                }
                clientHidden = eventColumns.hidden(currentUser.getId(), participant.getEvent().getId());
                if (clientHidden.contains("approvalStatus")) {
                    return ResponseEntity.status(403).body("Kolom persetujuan klien tidak aktif untuk event ini.");
                }
            } else if (!canUpdateParticipant(currentUser, participant)) {
                return ResponseEntity.status(403).body("Forbidden: You cannot update another PIC's participant");
            }
            if (confirmationStatus != null && !isValidConfirmationStatus(confirmationStatus)) {
                return ResponseEntity.badRequest().body("Invalid confirmationStatus. Must be pending, approve, or decline.");
            }
            if (preEventApprovalStatus != null && !isValidConfirmationStatus(preEventApprovalStatus)) {
                return ResponseEntity.badRequest().body("Invalid preEventApprovalStatus. Must be pending, approve, or decline.");
            }
            if (participantStatus != null) {
                try {
                    participant.setParticipantStatus(ParticipantStatus.valueOf(participantStatus));
                } catch (IllegalArgumentException e) {
                    return ResponseEntity.badRequest().body("Invalid participantStatus. Must be a valid ParticipantStatus enum value.");
                }
            }
            if (attendanceStatus != null) {
                try {
                    participant.setAttendanceStatus(AttendanceStatus.valueOf(attendanceStatus));
                } catch (IllegalArgumentException e) {
                    return ResponseEntity.badRequest().body("Invalid attendanceStatus. Must be invited, registered, attended, no_show, or cancelled.");
                }
            }
            if (notes != null) {
                participant.setNotes(protectedApprovalNotes(participant, notes));
            }
            if (confirmationStatus != null) {
                participant.setConfirmationStatus(confirmationStatus);
            }
            if (preEventApprovalStatus != null) {
                participant.setPreEventApprovalStatus(preEventApprovalStatus);
                participant.setNotes(setPreEventApprovalStatus(participant.getNotes(), preEventApprovalStatus));
            }
            if (participantCategory != null) {
                participant.setParticipantCategory(participantCategory);
            }
            if (callStatus != null) {
                participant.setCallStatus(callStatus);
            }
            if (emailStatus != null) {
                participant.setEmailStatus(emailStatus);
            }
            if (whatsappStatus != null) {
                participant.setWhatsappStatus(whatsappStatus);
            }
            if (meetingStatus != null) {
                participant.setMeetingStatus(meetingStatus);
            }
            if (businessChallenges != null) {
                participant.setBusinessChallenges(businessChallenges);
            }
            if (projectInfo != null) {
                participant.setProjectInfo(projectInfo);
            }
            if (timeline != null) {
                participant.setTimeline(timeline);
            }
            if (reminderH7 != null) {
                participant.setReminderH7(reminderH7.trim().isEmpty() ? null : reminderH7);
            }
            if (reminderH3 != null) {
                participant.setReminderH3(reminderH3.trim().isEmpty() ? null : reminderH3);
            }
            if (reminderH1 != null) {
                participant.setReminderH1(reminderH1.trim().isEmpty() ? null : reminderH1);
            }
            if (reminderHariH != null) {
                participant.setReminderHariH(reminderHariH.trim().isEmpty() ? null : reminderHariH);
            }
            EventParticipant savedParticipant = eventParticipantRepository.save(participant);
            if (confirmationStatus != null) {
                EmsIdentityReview.refresh(eventParticipantRepository, participant.getEvent().getId());
                savedParticipant = eventParticipantRepository.findById(id).orElse(savedParticipant);
            }
            List<String> changes = describeParticipantChanges(beforeValues, savedParticipant);
            if (!changes.isEmpty()) {
                String eventName = savedParticipant.getEvent() != null && savedParticipant.getEvent().getName() != null
                        ? savedParticipant.getEvent().getName()
                        : "Tanpa Nama Event";
                auditLogService.recordUserAction(
                        currentUser,
                        "EVENT_PARTICIPANT",
                        "UPDATE",
                        savedParticipant.getId(),
                        participantDisplayName(savedParticipant),
                        "Mengubah peserta '" + participantDisplayName(savedParticipant) + "' di event '" + eventName + "'. Perubahan: " + String.join(", ", changes)
                );
            }
            if (clientHidden != null) {
                return ResponseEntity.ok(eventColumns.visible(savedParticipant, clientHidden));
            }
            return ResponseEntity.ok(savedParticipant);
        }).orElse(ResponseEntity.notFound().build());
    }

    @PatchMapping("/bulk")
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<?> bulkUpdateParticipants(
            @RequestBody BulkUpdateRequest request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can bulk update event participants");
        }
        if (request.getParticipantIds() == null || request.getParticipantIds().isEmpty()) {
            return ResponseEntity.badRequest().body("participantIds is required");
        }
        if (request.getPreEventApprovalStatus() != null && !isValidConfirmationStatus(request.getPreEventApprovalStatus())) {
            return ResponseEntity.badRequest().body("Invalid preEventApprovalStatus");
        }
        String requestedPic = safe(request.getPicName()).trim();
        boolean releasePic = request.isReleasePic() || "not set".equalsIgnoreCase(requestedPic);
        boolean transferPic = request.getPicName() != null && !releasePic;
        if ((request.isReleasePic() && request.getPicName() != null) || (releasePic && request.getNotes() != null)) {
            return ResponseEntity.badRequest().body("Pelepasan PIC tidak dapat digabung dengan penugasan PIC atau perubahan catatan.");
        }
        if (transferPic && requestedPic.isEmpty()) {
            return ResponseEntity.badRequest().body("Pilih PIC tujuan yang valid.");
        }
        List<Long> participantIds = request.getParticipantIds().stream().filter(Objects::nonNull).distinct().toList();
        if (participantIds.isEmpty()) {
            return ResponseEntity.badRequest().body("participantIds is required");
        }
        if (releasePic || transferPic) {
            Set<Long> eventIds = currentUser.getAllowedEventIds();
            eventParticipantRepository.lockParticipantIds(participantIds, securityHelper.hasRole(currentUser, Role.ADMIN),
                    eventIds == null || eventIds.isEmpty() ? List.of(-1L) : new ArrayList<>(eventIds));
        }

        List<EventParticipant> updatedParticipants = new ArrayList<>();
        List<String> updatedNames = new ArrayList<>();
        int skippedCount = 0;
        List<EventParticipant> selectedParticipants = new ArrayList<>();
        for (Long participantId : participantIds) {
            EventParticipant participant = eventParticipantRepository.findById(participantId).orElse(null);
            if (participant == null) {
                skippedCount++;
                continue;
            }
            if (!canAccessEvent(currentUser, participant)) {
                skippedCount++;
                continue;
            }
            if (!canUpdateParticipant(currentUser, participant)) {
                skippedCount++;
                continue;
            }
            selectedParticipants.add(participant);
        }

        Map<Long, String> destinationNames = new LinkedHashMap<>();
        if (transferPic && !selectedParticipants.isEmpty()) {
            List<AppUser> picUsers = userRepository.findAll().stream()
                    .filter(user -> securityHelper.hasAnyRole(user, Role.ADMIN, Role.MANAGER))
                    .toList();
            for (Long eventId : selectedParticipants.stream().map(row -> row.getEvent().getId()).distinct().toList()) {
                String destination = resolveTransferPic(picUsers, eventId, requestedPic);
                if (destination == null) {
                    return ResponseEntity.badRequest().body("PIC tujuan harus unik dan punya akses sebagai PIC di event peserta.");
                }
                destinationNames.put(eventId, destination);
            }
        }

        for (EventParticipant participant : selectedParticipants) {
            if (request.getParticipantStatus() != null) {
                try {
                    participant.setParticipantStatus(ParticipantStatus.valueOf(request.getParticipantStatus()));
                } catch (IllegalArgumentException e) {
                    return ResponseEntity.badRequest().body("Invalid participantStatus");
                }
            }
            if (request.getAttendanceStatus() != null) {
                try {
                    participant.setAttendanceStatus(AttendanceStatus.valueOf(request.getAttendanceStatus()));
                } catch (IllegalArgumentException e) {
                    return ResponseEntity.badRequest().body("Invalid attendanceStatus");
                }
            }
            if (request.getConfirmationStatus() != null) {
                if (!isValidConfirmationStatus(request.getConfirmationStatus())) {
                    return ResponseEntity.badRequest().body("Invalid confirmationStatus");
                }
                participant.setConfirmationStatus(request.getConfirmationStatus());
            }
            if (request.getPreEventApprovalStatus() != null) {
                participant.setPreEventApprovalStatus(request.getPreEventApprovalStatus());
                participant.setNotes(setPreEventApprovalStatus(participant.getNotes(), request.getPreEventApprovalStatus()));
            }
            if (request.getReminderH7() != null) {
                participant.setReminderH7(request.getReminderH7().trim().isEmpty() ? null : request.getReminderH7());
            }
            if (request.getReminderH3() != null) {
                participant.setReminderH3(request.getReminderH3().trim().isEmpty() ? null : request.getReminderH3());
            }
            if (request.getReminderH1() != null) {
                participant.setReminderH1(request.getReminderH1().trim().isEmpty() ? null : request.getReminderH1());
            }
            if (request.getReminderHariH() != null) {
                participant.setReminderHariH(request.getReminderHariH().trim().isEmpty() ? null : request.getReminderHariH());
            }
            if (request.getCallStatus() != null) {
                participant.setCallStatus(request.getCallStatus());
            }
            if (request.getEmailStatus() != null) {
                participant.setEmailStatus(request.getEmailStatus());
            }
            if (request.getWhatsappStatus() != null) {
                participant.setWhatsappStatus(request.getWhatsappStatus());
            }
            if (request.getMeetingStatus() != null) {
                participant.setMeetingStatus(request.getMeetingStatus());
            }
            if (request.getParticipantCategory() != null) {
                participant.setParticipantCategory(request.getParticipantCategory());
            }
            if (request.getBusinessChallenges() != null) {
                participant.setBusinessChallenges(request.getBusinessChallenges());
            }
            if (request.getProjectInfo() != null) {
                participant.setProjectInfo(request.getProjectInfo());
            }
            if (request.getTimeline() != null) {
                participant.setTimeline(request.getTimeline());
            }
            if (request.getNotes() != null) {
                participant.setNotes(protectedApprovalNotes(participant, request.getNotes()));
            }
            if (releasePic) {
                participant.setNotes(setPic(participant.getNotes(), ""));
            } else if (transferPic) {
                participant.setNotes(setPic(participant.getNotes(), destinationNames.get(participant.getEvent().getId())));
            }

            EventParticipant savedParticipant = eventParticipantRepository.save(participant);
            updatedParticipants.add(savedParticipant);
            updatedNames.add(participantDisplayName(savedParticipant));
        }

        if (!updatedParticipants.isEmpty()) {
            if (request.getConfirmationStatus() != null) {
                updatedParticipants.stream().map(participant -> participant.getEvent().getId()).distinct()
                        .forEach(eventId -> EmsIdentityReview.refresh(eventParticipantRepository, eventId));
                updatedParticipants.replaceAll(participant -> eventParticipantRepository.findById(participant.getId()).orElse(participant));
            }
            Event firstEvent = updatedParticipants.get(0).getEvent();
            String eventName = firstEvent != null && firstEvent.getName() != null ? firstEvent.getName() : "Tanpa Nama Event";
            auditLogService.recordUserAction(
                    currentUser,
                    "EVENT_PARTICIPANT",
                    "BULK_UPDATE",
                    firstEvent != null ? firstEvent.getId() : null,
                    eventName,
                    "Bulk update peserta pada event '" + eventName + "' sebanyak " + updatedParticipants.size()
                            + " data, skipped " + skippedCount
                            + ". Field: " + summarizeBulkUpdatedFields(request)
                            + ". Peserta: " + summarizeNames(updatedNames)
            );
        }

        return ResponseEntity.ok(java.util.Map.of(
                "updatedCount", updatedParticipants.size(),
                "skippedCount", skippedCount,
                "items", updatedParticipants
        ));
    }

    @PostMapping("/{id}/activities")
    public ResponseEntity<?> addActivity(
            @PathVariable Long id,
            @RequestBody ActivityRequest request,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        return eventParticipantRepository.findById(id).map(participant -> {
            if (isViewer(currentUser)) {
                return ResponseEntity.status(403).body("Forbidden: Viewer can only view activities");
            }
            EventParticipantActivity activity = EventParticipantActivity.builder()
                    .eventParticipant(participant)
                    .activityType(request.getActivityType())
                    .status(request.getStatus())
                    .notes(request.getNotes())
                    .createdBy(currentUser.getUsername())
                    .build();
            
            EventParticipantActivity savedActivity = eventParticipantActivityRepository.save(activity);

            // Sync status to the EventParticipant
            if ("CALL".equalsIgnoreCase(request.getActivityType())) {
                participant.setCallStatus(request.getStatus());
            } else if ("EMAIL".equalsIgnoreCase(request.getActivityType())) {
                participant.setEmailStatus(request.getStatus());
            } else if ("WHATSAPP".equalsIgnoreCase(request.getActivityType())) {
                participant.setWhatsappStatus(request.getStatus());
            } else if ("MEETING".equalsIgnoreCase(request.getActivityType())) {
                participant.setMeetingStatus(request.getStatus());
            }
            eventParticipantRepository.save(participant);

            return ResponseEntity.ok(savedActivity);
        }).orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/activities")
    public ResponseEntity<?> getActivities(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (isViewer(currentUser)) {
            return ResponseEntity.status(403).body("Forbidden: Viewer cannot view activity logs");
        }

        return eventParticipantRepository.findById(id).map(participant -> {
            if (!canAccessEvent(currentUser, participant)) {
                return ResponseEntity.status(403).body("Forbidden: Viewer cannot view this event");
            }
            return ResponseEntity.ok(eventParticipantActivityRepository.findByEventParticipantIdOrderByCreatedAtDesc(id));
        }).orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/event/{eventId}/activities")
    public ResponseEntity<?> getEventActivities(
            @PathVariable Long eventId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (isViewer(currentUser)) {
            return ResponseEntity.status(403).body("Forbidden: Viewer cannot view activity logs");
        }

        if (startDate != null && !startDate.trim().isEmpty() && endDate != null && !endDate.trim().isEmpty()) {
            try {
                LocalDateTime start = reportMidnight(LocalDate.parse(startDate.trim()));
                LocalDateTime end = reportMidnight(LocalDate.parse(endDate.trim()).plusDays(1));
                return ResponseEntity.ok(eventParticipantActivityRepository.findByEventIdAndDateRange(eventId, start, end));
            } catch (Exception e) {
                // Fallback if parsing fails
            }
        }

        return ResponseEntity.ok(eventParticipantActivityRepository.findByEventParticipantEventId(eventId));
    }

    @GetMapping("/event/{eventId}/activity-summary")
    public ResponseEntity<?> getEventActivitySummary(
            @PathVariable Long eventId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String pic,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (isViewer(currentUser)) {
            return ResponseEntity.status(403).body("Forbidden: Viewer cannot view activity summary");
        }
        if (!canAccessEvent(currentUser, eventId)) {
            return ResponseEntity.status(403).body("Forbidden: You don't have access to this event");
        }

        String effectivePic = resolveEffectiveActivityPic(currentUser, pic);
        List<EventParticipantActivity> activities;

        if (startDate != null && !startDate.trim().isEmpty() && endDate != null && !endDate.trim().isEmpty()) {
            try {
                LocalDateTime start = reportMidnight(LocalDate.parse(startDate.trim()));
                LocalDateTime end = reportMidnight(LocalDate.parse(endDate.trim()).plusDays(1));
                activities = eventParticipantActivityRepository.findByEventIdAndDateRange(eventId, start, end);
            } catch (Exception e) {
                activities = eventParticipantActivityRepository.findByEventParticipantEventId(eventId);
            }
        } else {
            activities = eventParticipantActivityRepository.findByEventParticipantEventId(eventId);
        }

        List<EventParticipantActivity> scopedActivities = activities.stream()
                .filter(activity -> matchesActivityPic(activity, effectivePic))
                .toList();

        long callCount = scopedActivities.stream().filter(activity -> "CALL".equalsIgnoreCase(activity.getActivityType())).count();
        long whatsappCount = scopedActivities.stream().filter(activity -> "WHATSAPP".equalsIgnoreCase(activity.getActivityType())).count();
        long emailCount = scopedActivities.stream().filter(activity -> "EMAIL".equalsIgnoreCase(activity.getActivityType())).count();
        long meetingCount = scopedActivities.stream().filter(activity -> "MEETING".equalsIgnoreCase(activity.getActivityType())).count();
        List<EventParticipant> eventParticipants = eventParticipantRepository.findByEventId(eventId).stream()
                .filter(participant -> matchesParticipantPic(participant, effectivePic))
                .toList();
        List<EventParticipant> scopedParticipants = filterParticipantsByActivityWindow(eventParticipants, scopedActivities, startDate, endDate);

        return ResponseEntity.ok(Map.of(
                "eventId", eventId,
                "pic", effectivePic == null ? "" : effectivePic,
                "startDate", startDate == null ? "" : startDate,
                "endDate", endDate == null ? "" : endDate,
                "totalActivities", scopedActivities.size(),
                "byType", Map.of(
                        "call", callCount,
                        "whatsapp", whatsappCount,
                        "email", emailCount,
                        "meeting", meetingCount
                ),
                "participantsSummary", Map.of(
                        "totalParticipants", scopedParticipants.size(),
                        "totalAssignedParticipants", eventParticipants.size(),
                        "registered", countRegistered(scopedParticipants),
                        "tentative", countTentative(scopedParticipants),
                        "notRespond", countParticipantStatus(scopedParticipants, "not_respond_yet"),
                        "notInterest", countParticipantStatus(scopedParticipants, "not_interest")
                )
        ));
    }

    @GetMapping("/emails/track/{activityId}")
    public ResponseEntity<byte[]> trackEmailOpen(@PathVariable Long activityId) {
        eventParticipantActivityRepository.findById(activityId).ifPresent(activity -> {
            if ("EMAIL".equalsIgnoreCase(activity.getActivityType()) && !"OPENED".equalsIgnoreCase(activity.getStatus())) {
                activity.setStatus("OPENED");
                eventParticipantActivityRepository.save(activity);

                // Also update the status on the participant itself
                EventParticipant participant = activity.getEventParticipant();
                participant.setEmailStatus("OPENED");
                eventParticipantRepository.save(participant);
            }
        });

        // Return a 1x1 transparent PNG pixel
        byte[] transparentPixel = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4,
            (byte) 0x89, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41, 0x54, 0x78, (byte) 0x9C, 0x63, 0x00, 0x01, 0x00,
            0x00, 0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, (byte) 0xB4, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            (byte) 0xAE, 0x42, 0x60, (byte) 0x82
        };

        return ResponseEntity.ok()
                .header("Content-Type", "image/png")
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .body(transparentPixel);
    }

    @DeleteMapping("/{id}")
    @org.springframework.transaction.annotation.Transactional
    public ResponseEntity<?> deleteEventParticipant(
            @PathVariable Long id,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (!securityHelper.hasAnyRole(currentUser, Role.ADMIN, Role.MANAGER)) {
            return ResponseEntity.status(403).body("Forbidden: Only ADMIN or MANAGER can delete event participants");
        }

        return eventParticipantRepository.findById(id).map(participant -> {
            List<EventParticipantActivity> activities = eventParticipantActivityRepository.findByEventParticipantIdOrderByCreatedAtDesc(id);
            if (activities != null && !activities.isEmpty()) {
                eventParticipantActivityRepository.deleteAll(activities);
            }
            String participantName = participantDisplayName(participant);
            String eventName = participant.getEvent() != null && participant.getEvent().getName() != null
                    ? participant.getEvent().getName()
                    : "Tanpa Nama Event";
            eventParticipantRepository.delete(participant);
            if (participant.getEvent() != null) EmsIdentityReview.refresh(eventParticipantRepository, participant.getEvent().getId());
            auditLogService.recordUserAction(
                    currentUser,
                    "EVENT_PARTICIPANT",
                    "DELETE",
                    id,
                    participantName,
                    "Menghapus peserta '" + participantName + "' dari event '" + eventName + "'"
            );
            return ResponseEntity.ok().build();
        }).orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/report/{eventId}")
    public ResponseEntity<?> getEventReport(
            @PathVariable Long eventId,
            @RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        if (isViewer(currentUser)) {
            return ResponseEntity.status(403).body("Forbidden: Viewer cannot view activity reports");
        }

        List<EventParticipant> participants = eventParticipantRepository.findByEventId(eventId);
        List<EventParticipantActivity> activities = eventParticipantActivityRepository.findByEventParticipantEventId(eventId);

        long emailSent = activities.stream().filter(a -> "EMAIL".equalsIgnoreCase(a.getActivityType())).count();
        long emailOpened = activities.stream().filter(a -> "EMAIL".equalsIgnoreCase(a.getActivityType()) && "OPENED".equalsIgnoreCase(a.getStatus())).count();
        long emailResponded = activities.stream().filter(a -> "EMAIL".equalsIgnoreCase(a.getActivityType()) && "RESPONDED".equalsIgnoreCase(a.getStatus())).count();

        long callsMade = activities.stream().filter(a -> "CALL".equalsIgnoreCase(a.getActivityType())).count();
        long connectedCalls = activities.stream().filter(a -> "CALL".equalsIgnoreCase(a.getActivityType()) && "CONNECTED".equalsIgnoreCase(a.getStatus())).count();

        long waSent = activities.stream().filter(a -> "WHATSAPP".equalsIgnoreCase(a.getActivityType())).count();
        long waResponded = activities.stream().filter(a -> "WHATSAPP".equalsIgnoreCase(a.getActivityType()) && "RESPONDED".equalsIgnoreCase(a.getStatus())).count();

        long hotParticipants = participants.stream().filter(p -> "HOT".equalsIgnoreCase(p.getParticipantCategory())).count();
        long warmParticipants = participants.stream().filter(p -> "WARM".equalsIgnoreCase(p.getParticipantCategory())).count();
        long meetingsSecured = participants.stream().filter(p -> "CONFIRMED".equalsIgnoreCase(p.getMeetingStatus())).count();

        double emailOpenRate = emailSent > 0 ? ((double) emailOpened / emailSent) * 100 : 0.0;
        double emailResponseRate = emailSent > 0 ? ((double) emailResponded / emailSent) * 100 : 0.0;
        double waResponseRate = waSent > 0 ? ((double) waResponded / waSent) * 100 : 0.0;

        java.util.Map<String, Object> report = new java.util.HashMap<>();
        report.put("totalEmailSent", emailSent);
        report.put("emailOpenRate", emailOpenRate);
        report.put("emailResponseRate", emailResponseRate);
        report.put("totalCallsMade", callsMade);
        report.put("connectedCalls", connectedCalls);
        report.put("whatsappSent", waSent);
        report.put("whatsappResponseRate", waResponseRate);
        report.put("hotParticipants", hotParticipants);
        report.put("warmParticipants", warmParticipants);
        report.put("meetingsSecured", meetingsSecured);

        return ResponseEntity.ok(report);
    }

    @lombok.Data
    public static class ActivityRequest {
        private String activityType;
        private String status;
        private String notes;
    }

    @lombok.Data
    public static class EventParticipantRequest {
        private Long eventId;
        private Long databaseId;
        private List<Long> databaseIds;
        private boolean summaryOnly;
        private String participantStatus;
        private String attendanceStatus;
        private String confirmationStatus;
        private String preEventApprovalStatus;
        private String notes;
    }

    @lombok.Data
    public static class BulkUpdateRequest {
        private List<Long> participantIds;
        private String participantStatus;
        private String attendanceStatus;
        private String confirmationStatus;
        private String preEventApprovalStatus;
        private String reminderH7;
        private String reminderH3;
        private String reminderH1;
        private String reminderHariH;
        private String callStatus;
        private String emailStatus;
        private String whatsappStatus;
        private String meetingStatus;
        private String participantCategory;
        private String businessChallenges;
        private String projectInfo;
        private String timeline;
        private String notes;
        private String picName;
        private boolean releasePic;
    }

    private boolean isViewer(AppUser user) {
        return securityHelper.hasRole(user, Role.USER) && !securityHelper.hasAnyRole(user, Role.ADMIN, Role.MANAGER);
    }

    private boolean canAccessEvent(AppUser user, Long eventId) {
        return securityHelper.hasRole(user, Role.ADMIN)
                || (user.getAllowedEventIds() != null && user.getAllowedEventIds().contains(eventId));
    }

    private boolean canAccessEvent(AppUser user, EventParticipant participant) {
        return participant.getEvent() != null && canAccessEvent(user, participant.getEvent().getId());
    }

    private boolean canUpdateParticipant(AppUser user, EventParticipant participant) {
        if (securityHelper.hasRole(user, Role.ADMIN)) {
            return true;
        }
        if (!canAccessEvent(user, participant)) {
            return false;
        }
        String picName = safe(extractPicName(participant.getNotes())).trim().toLowerCase(Locale.ROOT);
        if (picName.isBlank() || "admin".equals(picName)) {
            return true;
        }
        String fullName = safe(user.getFullName()).trim().toLowerCase(Locale.ROOT);
        String username = safe(user.getUsername()).trim().toLowerCase(Locale.ROOT);
        return picName.equals(fullName) || picName.equals(username);
    }

    private String resolveEffectiveActivityPic(AppUser currentUser, String requestedPic) {
        if (currentUser == null) {
            return "";
        }
        if (securityHelper.hasRole(currentUser, Role.ADMIN)) {
            return requestedPic == null ? "" : requestedPic.trim();
        }
        return safe(currentUser.getFullName()).isBlank()
                ? safe(currentUser.getUsername()).trim()
                : safe(currentUser.getFullName()).trim();
    }

    private boolean matchesActivityPic(EventParticipantActivity activity, String pic) {
        if (pic == null || pic.isBlank()) {
            return true;
        }

        Set<String> picAliases = resolveActivityPicAliases(pic);
        if (picAliases.isEmpty()) {
            return true;
        }

        String createdBy = safe(activity.getCreatedBy()).trim().toLowerCase(Locale.ROOT);
        return picAliases.contains(createdBy);
    }

    private boolean matchesParticipantPic(EventParticipant participant, String pic) {
        if (pic == null || pic.isBlank()) {
            return true;
        }
        Set<String> picAliases = resolveActivityPicAliases(pic);
        if (picAliases.isEmpty()) {
            return true;
        }
        String participantPic = safe(extractPicName(participant.getNotes())).trim().toLowerCase(Locale.ROOT);
        return picAliases.contains(participantPic);
    }

    private List<EventParticipant> filterParticipantsByActivityWindow(
            List<EventParticipant> participants,
            List<EventParticipantActivity> scopedActivities,
            String startDate,
            String endDate) {
        if ((startDate == null || startDate.isBlank()) && (endDate == null || endDate.isBlank())) {
            return participants;
        }

        return participants.stream()
                .filter(participant -> isParticipantWithinRange(participant, scopedActivities, startDate, endDate))
                .toList();
    }

    private boolean isParticipantWithinRange(
            EventParticipant participant,
            List<EventParticipantActivity> scopedActivities,
            String startDate,
            String endDate) {
        return isDateWithinRange(participant.getCreatedAt(), startDate, endDate)
                || isDateWithinRange(participant.getUpdatedAt(), startDate, endDate)
                || isDateWithinRange(participant.getRequestedAt(), startDate, endDate)
                || isDateWithinRange(participant.getRespondedAt(), startDate, endDate)
                || scopedActivities.stream().anyMatch(activity -> matchesParticipantActivity(participant, activity));
    }

    private boolean matchesParticipantActivity(EventParticipant participant, EventParticipantActivity activity) {
        if (activity.getEventParticipant() != null && participant.getId() != null) {
            return participant.getId().equals(activity.getEventParticipant().getId());
        }

        String participantName = String.join(" ",
                safe(participant.getDatabase() != null ? participant.getDatabase().getFirstName() : null),
                safe(participant.getDatabase() != null ? participant.getDatabase().getLastName() : null)
        ).trim().toLowerCase(Locale.ROOT);
        return !participantName.isBlank()
                && participantName.equals(safe(activity.getParticipantName()).trim().toLowerCase(Locale.ROOT));
    }

    private static final ZoneId REPORT_ZONE = ZoneId.of("Asia/Jakarta");

    static LocalDateTime reportMidnight(LocalDate day) {
        return day.atStartOfDay(REPORT_ZONE).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    private boolean isDateWithinRange(LocalDateTime dateTime, String startDate, String endDate) {
        if (dateTime == null) {
            return false;
        }

        LocalDate date = dateTime.atZone(ZoneId.systemDefault()).withZoneSameInstant(REPORT_ZONE).toLocalDate();
        if (startDate != null && !startDate.isBlank()) {
            try {
                if (date.isBefore(LocalDate.parse(startDate.trim()))) {
                    return false;
                }
            } catch (Exception ignored) {
            }
        }
        if (endDate != null && !endDate.isBlank()) {
            try {
                if (date.isAfter(LocalDate.parse(endDate.trim()))) {
                    return false;
                }
            } catch (Exception ignored) {
            }
        }
        return true;
    }

    private long countRegistered(List<EventParticipant> participants) {
        return participants.stream().filter(this::isRegisteredParticipantForSummary).count();
    }

    private long countTentative(List<EventParticipant> participants) {
        return participants.stream()
                .filter(participant -> {
                    String status = participant.getParticipantStatus() != null
                            ? participant.getParticipantStatus().name().toLowerCase(Locale.ROOT)
                            : "";
                    return "tentative".equals(status) || "yellow".equals(status);
                })
                .count();
    }

    private long countParticipantStatus(List<EventParticipant> participants, String targetStatus) {
        return participants.stream()
                .filter(participant -> {
                    String status = participant.getParticipantStatus() != null
                            ? participant.getParticipantStatus().name().toLowerCase(Locale.ROOT)
                            : "";
                    if ("not_respond_yet".equals(targetStatus)) {
                        return status.isBlank() || "white".equals(status) || "not_respond_yet".equals(status) || "not_respon_yet".equals(status) || status.startsWith("not_respond_");
                    }
                    return "not_interest".equals(targetStatus) && ("not_interest".equals(status) || "red".equals(status));
                })
                .count();
    }

    private boolean isRegisteredParticipantForSummary(EventParticipant participant) {
        String participantStatus = participant.getParticipantStatus() != null
                ? participant.getParticipantStatus().name().toLowerCase(Locale.ROOT)
                : "";
        String attendanceStatus = participant.getAttendanceStatus() != null
                ? participant.getAttendanceStatus().name().toLowerCase(Locale.ROOT)
                : "";
        boolean registeredRemark = Objects.equals(participantStatus, "registered")
                || Objects.equals(participantStatus, "green")
                || Objects.equals(participantStatus, "confirm")
                || Objects.equals(participantStatus, "confirmed");
        return registeredRemark || !EventApprovalPolicy.isEmsManaged(participant.getEvent())
                && (Objects.equals(attendanceStatus, "registered") || Objects.equals(attendanceStatus, "attended"));
    }

    private Set<String> resolveActivityPicAliases(String pic) {
        Set<String> aliases = new HashSet<>();
        String normalizedPic = safe(pic).trim().toLowerCase(Locale.ROOT);
        if (normalizedPic.isBlank()) {
            return aliases;
        }

        aliases.add(normalizedPic);
        for (AppUser user : userRepository.findAll()) {
            String fullName = safe(user.getFullName()).trim().toLowerCase(Locale.ROOT);
            String username = safe(user.getUsername()).trim().toLowerCase(Locale.ROOT);
            if (normalizedPic.equals(fullName) || normalizedPic.equals(username)) {
                if (!fullName.isBlank()) {
                    aliases.add(fullName);
                }
                if (!username.isBlank()) {
                    aliases.add(username);
                }
            }
        }

        return aliases;
    }

    private String extractPicName(String notes) {
        if (notes == null || notes.isBlank()) {
            return "";
        }
        java.util.regex.Matcher matcher = PIC_PATTERN.matcher(notes);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return "";
    }

    private String resolveTransferPic(List<AppUser> picUsers, Long eventId, String requestedPic) {
        List<AppUser> eligible = picUsers.stream()
                .filter(user -> user.getAllowedEventIds() != null && user.getAllowedEventIds().contains(eventId))
                .toList();
        List<AppUser> matches = eligible.stream().filter(user -> matchesPicName(user, requestedPic)).toList();
        if (matches.size() != 1) {
            return null;
        }
        AppUser recipient = matches.get(0);
        String name = safe(recipient.getFullName()).trim();
        if (name.isEmpty()) name = safe(recipient.getUsername()).trim();
        if (name.isEmpty() || "admin".equalsIgnoreCase(name) || "not set".equalsIgnoreCase(name)
                || name.indexOf('[') >= 0 || name.indexOf(']') >= 0 || name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0) {
            return null;
        }
        String canonical = name;
        return eligible.stream().anyMatch(user -> user != recipient && matchesPicName(user, canonical)) ? null : canonical;
    }

    private boolean matchesPicName(AppUser user, String name) {
        return name.equalsIgnoreCase(safe(user.getFullName()).trim()) || name.equalsIgnoreCase(safe(user.getUsername()).trim());
    }

    private boolean hasOnlyConfirmationStatus(
            String participantStatus,
            String attendanceStatus,
            String notes,
            String participantCategory,
            String callStatus,
            String emailStatus,
            String whatsappStatus,
            String meetingStatus,
            String businessChallenges,
            String projectInfo,
            String timeline,
            String reminderH7,
            String reminderH3,
            String reminderH1,
            String reminderHariH,
            String confirmationStatus,
            String preEventApprovalStatus) {
        return confirmationStatus != null
                && participantStatus == null
                && attendanceStatus == null
                && notes == null
                && participantCategory == null
                && callStatus == null
                && emailStatus == null
                && whatsappStatus == null
                && meetingStatus == null
                && businessChallenges == null
                && projectInfo == null
                && timeline == null
                && reminderH7 == null
                && reminderH3 == null
                && reminderH1 == null
                && reminderHariH == null
                && preEventApprovalStatus == null;
    }

    private boolean isValidConfirmationStatus(String confirmationStatus) {
        return "pending".equalsIgnoreCase(confirmationStatus)
                || "approve".equalsIgnoreCase(confirmationStatus)
                || "decline".equalsIgnoreCase(confirmationStatus);
    }

    private String protectedApprovalNotes(EventParticipant participant, String notes) {
        if (!EventApprovalPolicy.isEmsManaged(participant.getEvent())) return notes;
        String current = participant.getPreEventApprovalStatus();
        if (!isValidConfirmationStatus(current)) {
            var legacy = Pattern.compile("(?i)\\[PreEventApproval:\\s*([^\\]]+)\\]").matcher(safe(participant.getNotes()));
            current = legacy.find() ? legacy.group(1) : "pending";
        }
        return setPreEventApprovalStatus(notes, EventApprovalPolicy.normalizeApproval(current));
    }

    private String setPic(String notes, String picName) {
        String cleanNotes = PIC_PATTERN.matcher(safe(notes)).replaceAll("").trim();
        return picName.isEmpty() ? cleanNotes : ("[PIC: " + picName + "] " + cleanNotes).trim();
    }

    private String setPreEventApprovalStatus(String notes, String status) {
        String safeStatus = "approve".equalsIgnoreCase(status) || "decline".equalsIgnoreCase(status) ? status.trim().toLowerCase(Locale.ROOT) : "pending";
        String cleanNotes = (notes == null ? "" : notes)
                .replaceAll("(?i)\\[PreEventApproval:\\s*[^\\]]+\\]", "")
                .replaceAll("\\s+", " ")
                .trim();
        return ("[PreEventApproval: " + safeStatus + "] " + cleanNotes).replaceAll("\\s+", " ").trim();
    }

    private Map<String, String> captureParticipantState(EventParticipant participant) {
        Map<String, String> state = new LinkedHashMap<>();
        state.put("participantStatus", enumName(participant.getParticipantStatus()));
        state.put("attendanceStatus", enumName(participant.getAttendanceStatus()));
        state.put("confirmationStatus", safe(participant.getConfirmationStatus()));
        state.put("preEventApprovalStatus", safe(participant.getPreEventApprovalStatus()));
        state.put("participantCategory", safe(participant.getParticipantCategory()));
        state.put("callStatus", safe(participant.getCallStatus()));
        state.put("emailStatus", safe(participant.getEmailStatus()));
        state.put("whatsappStatus", safe(participant.getWhatsappStatus()));
        state.put("meetingStatus", safe(participant.getMeetingStatus()));
        state.put("businessChallenges", safe(participant.getBusinessChallenges()));
        state.put("projectInfo", safe(participant.getProjectInfo()));
        state.put("timeline", safe(participant.getTimeline()));
        state.put("notes", safe(participant.getNotes()));
        state.put("reminderH7", safe(participant.getReminderH7()));
        state.put("reminderH3", safe(participant.getReminderH3()));
        state.put("reminderH1", safe(participant.getReminderH1()));
        state.put("reminderHariH", safe(participant.getReminderHariH()));
        return state;
    }

    private List<String> describeParticipantChanges(Map<String, String> beforeValues, EventParticipant participant) {
        Map<String, String> afterValues = captureParticipantState(participant);
        Map<String, String> labels = Map.ofEntries(
                Map.entry("participantStatus", "participant status"),
                Map.entry("attendanceStatus", "attendance status"),
                Map.entry("confirmationStatus", "confirmation status"),
                Map.entry("preEventApprovalStatus", "pre-event approval"),
                Map.entry("participantCategory", "participant category"),
                Map.entry("callStatus", "call status"),
                Map.entry("emailStatus", "email status"),
                Map.entry("whatsappStatus", "whatsapp status"),
                Map.entry("meetingStatus", "meeting status"),
                Map.entry("businessChallenges", "business challenges"),
                Map.entry("projectInfo", "project info"),
                Map.entry("timeline", "timeline"),
                Map.entry("notes", "notes"),
                Map.entry("reminderH7", "reminder H-7"),
                Map.entry("reminderH3", "reminder H-3"),
                Map.entry("reminderH1", "reminder H-1"),
                Map.entry("reminderHariH", "reminder Hari-H")
        );

        List<String> changes = new ArrayList<>();
        for (Map.Entry<String, String> entry : labels.entrySet()) {
            String key = entry.getKey();
            String before = safe(beforeValues.get(key));
            String after = safe(afterValues.get(key));
            if (!Objects.equals(before, after)) {
                changes.add(entry.getValue() + " '" + displayValue(before) + "' -> '" + displayValue(after) + "'");
            }
        }
        return changes;
    }

    private String summarizeBulkUpdatedFields(BulkUpdateRequest request) {
        List<String> fields = new ArrayList<>();
        if (request.getParticipantStatus() != null) fields.add("participant status");
        if (request.getAttendanceStatus() != null) fields.add("attendance status");
        if (request.getConfirmationStatus() != null) fields.add("confirmation status");
        if (request.getPreEventApprovalStatus() != null) fields.add("pre-event approval");
        if (request.getReminderH7() != null) fields.add("reminder H-7");
        if (request.getReminderH3() != null) fields.add("reminder H-3");
        if (request.getReminderH1() != null) fields.add("reminder H-1");
        if (request.getReminderHariH() != null) fields.add("reminder Hari-H");
        if (request.getCallStatus() != null) fields.add("call status");
        if (request.getEmailStatus() != null) fields.add("email status");
        if (request.getWhatsappStatus() != null) fields.add("whatsapp status");
        if (request.getMeetingStatus() != null) fields.add("meeting status");
        if (request.getParticipantCategory() != null) fields.add("participant category");
        if (request.getBusinessChallenges() != null) fields.add("business challenges");
        if (request.getProjectInfo() != null) fields.add("project info");
        if (request.getTimeline() != null) fields.add("timeline");
        if (request.getNotes() != null) fields.add("notes");
        if (request.isReleasePic() || "not set".equalsIgnoreCase(safe(request.getPicName()).trim())) fields.add("Lepas PIC");
        else if (request.getPicName() != null) fields.add("PIC");
        return fields.isEmpty() ? "tidak ada field terdeteksi" : String.join(", ", fields);
    }

    private String participantDisplayName(EventParticipant participant) {
        if (participant == null || participant.getDatabase() == null) {
            return "Peserta";
        }
        String firstName = safe(participant.getDatabase().getFirstName()).trim();
        String lastName = safe(participant.getDatabase().getLastName()).trim();
        String fullName = (firstName + " " + lastName).trim();
        return fullName.isEmpty() ? "Peserta #" + participant.getId() : fullName;
    }

    private String summarizeNames(List<String> names) {
        if (names == null || names.isEmpty()) {
            return "-";
        }
        if (names.size() <= 3) {
            return String.join(", ", names);
        }
        return String.join(", ", names.subList(0, 3)) + " +" + (names.size() - 3) + " lainnya";
    }

    private String enumName(Enum<?> value) {
        return value == null ? "" : value.name();
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    private String displayValue(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }
}
