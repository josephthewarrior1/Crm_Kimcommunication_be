package com.crm.service;

import com.crm.domain.EventParticipant;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class EventColumnService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    private static final Pattern PIC_PATTERN = Pattern.compile("\\[PIC:\\s*([^\\]]+)\\]", Pattern.CASE_INSENSITIVE);
    public static String extractPic(String notes) {
        if (notes == null) return "";
        var match = PIC_PATTERN.matcher(notes);
        return match.find() ? match.group(1).trim() : "";
    }

    static String withPic(String notes, String name) {
        String text = notes == null ? "" : notes.trim();
        String tag = "[PIC: " + name + "]";
        if (text.isEmpty()) return tag;
        if (extractPic(text).isBlank()) return tag + " " + text;
        return PIC_PATTERN.matcher(text).replaceAll(java.util.regex.Matcher.quoteReplacement(tag));
    }

    // Withhold ambiguous legacy addresses when either category is hidden.
    public static boolean visibleEmail(String type, boolean corporate, Set<String> hidden) {
        boolean personal = "personal".equalsIgnoreCase(type);
        boolean company = "company".equalsIgnoreCase(type) || corporate;
        return !(hidden.contains("officeEmail") && (company || !personal)
                || hidden.contains("personalEmail") && (personal || !company));
    }

    private static final Map<String, String> HEADERS = Map.ofEntries(
            Map.entry("companyName", "Company Name"), Map.entry("salutation", "Salutation"),
            Map.entry("firstName", "First Name"), Map.entry("lastName", "Last Name"),
            Map.entry("positionLevel", "Position"), Map.entry("jobTitle", "Job Title"),
            Map.entry("officePhone", "Office Phone"), Map.entry("mobilePhone", "Mobile Phone"),
            Map.entry("officeEmail", "Office Email"), Map.entry("personalEmail", "Personal Email"),
            Map.entry("industry", "Industry"), Map.entry("pic", "PIC"), Map.entry("notes", "Notes"),
            Map.entry("remarks", "Remarks"), Map.entry("telemarketingLogs", "Telemarketing Logs"),
            Map.entry("approvalStatus", "Client Approval"));

    public boolean save(Long userId, Long eventId, Map<String, Object> columns) {
        if (!HEADERS.keySet().equals(columns.keySet()) || !columns.values().stream().allMatch(Boolean.class::isInstance))
            return false;
        String hidden = columns.keySet().stream().filter(key -> Boolean.FALSE.equals(columns.get(key)))
                .sorted().collect(Collectors.joining(","));
        jdbc.update("""
                INSERT INTO user_event_columns (user_id, event_id, hidden_columns) VALUES (?, ?, ?)
                ON CONFLICT (user_id, COALESCE(event_id, 0)) DO UPDATE SET hidden_columns = EXCLUDED.hidden_columns
                """, userId, eventId, hidden);
        return true;
    }

    // NULL is the user default. An explicit empty list overrides it for just this event.
    public Set<String> hidden(Long userId, Long eventId) {
        return jdbc.query("""
                SELECT hidden_columns FROM user_event_columns WHERE user_id = ? AND (event_id = ? OR event_id IS NULL)
                ORDER BY event_id NULLS LAST LIMIT 1
                """, rs -> !rs.next() || rs.getString(1).isEmpty()
                ? Set.<String>of() : Set.of(rs.getString(1).split(",")), userId, eventId);
    }

    public static Map<String, Boolean> config(Set<String> hidden) {
        return HEADERS.keySet().stream().collect(Collectors.toMap(key -> key, key -> !hidden.contains(key)));
    }

    public static void filterExport(Map<String, Object> row, Set<String> hidden) {
        for (String key : hidden) row.remove(HEADERS.get(key));
        if (hidden.contains("approvalStatus")) row.keySet().removeAll(
                List.of("Pre Event Approval", "H-7", "H-3", "H-1", "Hari H"));
    }

    // Filter a detached JSON copy. A viewer may confirm a participant without changing the contact.
    public Object visible(EventParticipant participant, Set<String> hidden) {
        if (hidden.isEmpty()) return participant;
        ObjectNode row = json.valueToTree(participant);
        if (row.get("database") instanceof ObjectNode db) {
            db.remove(hidden);
            if (hidden.contains("mobilePhone")) db.remove("normalizedPhone");
            if (hidden.contains("companyName")) {
                db.remove(List.of("institutionName", "organizationGroupName", "organizationBrandName", "organizationBranchName"));
                row.remove(List.of("emsCompanyName", "emsIdentityReviewMessage"));
            }
            if (hidden.contains("officePhone")) db.remove("organizationOfficePhone");
            if (hidden.contains("industry")) db.remove("organizationIndustry");
            for (String key : List.of("company", "branch")) {
                if (!(db.get(key) instanceof ObjectNode office)) continue;
                if (hidden.contains("companyName")) office.remove(List.of("name", "brandName", "group", "company"));
                if (hidden.contains("officePhone")) office.remove("officePhone");
                if (hidden.contains("industry")) office.remove("industry");
            }
            if (db.get("emails") instanceof ArrayNode emails) {
                for (int i = emails.size() - 1; i >= 0; i--) {
                    var email = emails.get(i);
                    if (!visibleEmail(email.path("emailType").asText(), email.path("isCorporate").asBoolean(), hidden)) {
                        emails.remove(i);
                    }
                }
            }
        }
        if (hidden.contains("remarks")) row.remove("participantStatus");
        if (hidden.contains("telemarketingLogs"))
            row.remove(List.of("callStatus", "emailStatus", "whatsappStatus", "meetingStatus", "businessChallenges", "projectInfo", "timeline"));
        if (hidden.contains("approvalStatus"))
            row.remove(List.of("confirmationStatus", "preEventApprovalStatus", "emsApprovalStatus", "emsClientDeclineReviewRequired",
                    "emsIdentityReviewMessage", "attendanceStatus", "reminderH7", "reminderH3", "reminderH1", "reminderHariH"));
        if (hidden.contains("notes")) {
            row.remove("notes");
            if (!hidden.contains("pic")) row.put("pic", extractPic(participant.getNotes()));
        } else if (row.path("notes").isTextual()) {
            String notes = row.get("notes").asText();
            if (hidden.contains("pic")) notes = notes.replaceAll("(?i)\\[PIC:[^\\]]*\\]", "");
            if (hidden.contains("approvalStatus")) notes = notes.replaceAll("(?i)\\[PreEventApproval:[^\\]]*\\]", "");
            row.put("notes", notes.trim());
        }
        return row;
    }
}
