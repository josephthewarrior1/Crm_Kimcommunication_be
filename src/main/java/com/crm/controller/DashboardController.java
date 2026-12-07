package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.AttendanceStatus;
import com.crm.domain.PositionLevel;
import com.crm.domain.FlagStatus;
import com.crm.domain.Role;
import com.crm.repository.CompanyRepository;
import com.crm.repository.DashboardQueryRepository;
import com.crm.repository.GroupRepository;
import com.crm.service.SecurityHelper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {
    private static final PageRequest RECENT_EVENTS = PageRequest.of(0, 5);
    private static final PageRequest RECENT_FLAGS = PageRequest.of(0, 20);

    @Autowired
    private GroupRepository groupRepository;

    @Autowired
    private CompanyRepository companyRepository;

    @Autowired
    private DashboardQueryRepository dashboardQueries;

    @Autowired
    private SecurityHelper securityHelper;

    @GetMapping("/industry-summary")
    public ResponseEntity<?> getIndustrySummary(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        if (securityHelper.getAuthenticatedUser(authHeader) == null) {
            return ResponseEntity.status(401).body(Map.of("message", "Unauthorized"));
        }
        List<Map<String, Object>> items = companyRepository.summarizeIndustries().stream()
                .map(row -> Map.<String, Object>of(
                        "industry", row.getIndustry(),
                        "companyCount", row.getCompanyCount(),
                        "databaseCount", row.getDatabaseCount(),
                        "activeDatabaseCount", row.getActiveDatabaseCount(),
                        "inactiveDatabaseCount", row.getInactiveDatabaseCount()))
                .toList();
        return ResponseEntity.ok(Map.of(
                "totals", Map.of(
                        "industries", items.size(),
                        "companies", sumIndustryCount(items, "companyCount"),
                        "databases", sumIndustryCount(items, "databaseCount"),
                        "activeDatabases", sumIndustryCount(items, "activeDatabaseCount"),
                        "inactiveDatabases", sumIndustryCount(items, "inactiveDatabaseCount")),
                "items", items));
    }

    private long sumIndustryCount(List<Map<String, Object>> items, String field) {
        return items.stream().mapToLong(item -> ((Number) item.get(field)).longValue()).sum();
    }

    @GetMapping("/summary")
    public ResponseEntity<?> getDashboardSummary(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        AppUser currentUser = securityHelper.getAuthenticatedUser(authHeader);
        if (currentUser == null) {
            return ResponseEntity.status(401).body("Unauthorized");
        }

        boolean admin = securityHelper.hasRole(currentUser, Role.ADMIN);
        Set<Long> allowedEventIds = currentUser.getAllowedEventIds() != null ? currentUser.getAllowedEventIds() : Set.of();
        long visibleEventCount = admin ? dashboardQueries.count()
                : allowedEventIds.isEmpty() ? 0 : dashboardQueries.countByIdIn(allowedEventIds);
        List<DashboardQueryRepository.RecentEvent> recentEvents = admin ? dashboardQueries.findRecentEvents(RECENT_EVENTS)
                : allowedEventIds.isEmpty() ? List.of() : dashboardQueries.findRecentEventsForIds(allowedEventIds, RECENT_EVENTS);
        List<Long> recentEventIds = recentEvents.stream().map(DashboardQueryRepository.RecentEvent::getId).toList();
        Map<Long, DashboardQueryRepository.EventAttendance> attendanceByEventId = recentEventIds.isEmpty() ? Map.of()
                : dashboardQueries.countEventAttendance(recentEventIds, AttendanceStatus.attended).stream()
                        .collect(Collectors.toMap(DashboardQueryRepository.EventAttendance::getEventId, Function.identity()));

        List<Map<String, Object>> industryDistribution = dashboardQueries.countCompaniesByIndustry().stream()
                .collect(Collectors.groupingBy(row -> cleanIndustry(row.getIndustry()),
                        Collectors.summingLong(DashboardQueryRepository.IndustryCount::getTotal)))
                .entrySet()
                .stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                .map(entry -> Map.<String, Object>of("name", entry.getKey(), "value", entry.getValue()))
                .toList();

        List<Map<String, Object>> eventAttendancePerformance = recentEvents.stream()
                .map(event -> {
                    var attendance = attendanceByEventId.get(event.getId());
                    String name = safe(event.getName());
                    return Map.<String, Object>of(
                            "name", name.length() > 20 ? name.substring(0, 20) + "..." : name,
                            "Invited", attendance != null ? attendance.getInvited() : 0L,
                            "Attended", attendance != null ? attendance.getAttended() : 0L
                    );
                })
                .toList();

        List<Map<String, Object>> flaggedAlerts = dashboardQueries
                .findRecentFlags(List.of(FlagStatus.suspected, FlagStatus.confirmed), RECENT_FLAGS).stream()
                .map(flag -> Map.<String, Object>of(
                        "id", flag.getId(),
                        "nameUsed", safe(flag.getNameUsed()),
                        "emailUsed", safe(flag.getEmailUsed()),
                        "phoneUsed", safe(flag.getPhoneUsed()),
                        "flagReason", flag.getFlagReason() != null ? flag.getFlagReason().name() : "",
                        "evidenceNotes", safe(flag.getEvidenceNotes()),
                        "status", flag.getStatus() != null ? flag.getStatus().name() : ""
                ))
                .toList();

        Map<String, Long> otherPositionCounts = new LinkedHashMap<>();
        long activeDatabases = 0, cLevel = 0, managerial = 0, staff = 0, other = 0;
        for (var row : dashboardQueries.countActiveContactsByPosition()) {
            long count = row.getTotal();
            PositionLevel position = row.getPositionLevel();
            activeDatabases += count;
            if (position == PositionLevel.C_LEVEL_GM_DIRECTOR) cLevel += count;
            else if (position == PositionLevel.MANAGERIAL_HEAD) managerial += count;
            else if (position == PositionLevel.STAFF) staff += count;
            else {
                other += count;
                otherPositionCounts.merge(position != null ? position.getValue() : null, count, Long::sum);
            }
        }
        List<Map<String, Object>> otherPositions = otherPositionCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey(Comparator.nullsLast(String::compareTo))))
                .map(entry -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("position", entry.getKey());
                    row.put("count", entry.getValue());
                    return row;
                })
                .toList();

        return ResponseEntity.ok(Map.of(
                "metrics", Map.of(
                        "totalGroups", groupRepository.count(),
                        "totalCompanies", companyRepository.count(),
                        "totalDatabase", activeDatabases,
                        "totalEvents", visibleEventCount,
                        "suspectedTikus", flaggedAlerts.size()
                ),
                "positionSummary", Map.of("total", activeDatabases, "cLevel", cLevel,
                        "managerial", managerial, "staff", staff, "other", other, "otherPositions", otherPositions),
                "industryDistribution", industryDistribution,
                "eventAttendancePerformance", eventAttendancePerformance,
                "flaggedAlerts", flaggedAlerts
        ));
    }

    private String cleanIndustry(String industry) {
        return industry == null || industry.isBlank() ? "Unspecified" : industry.trim();
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }
}
