package com.crm.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** The caller checks event access and supplies the eligible PICs in rotation order. */
@Service
@RequiredArgsConstructor
public class EventAssignmentService {
    private final JdbcTemplate jdbc;
    private record Assignment(long id, String notes) {}

    @Transactional
    public int split(long eventId, List<String> names, boolean onlyUnassigned) {
        if (names.isEmpty()) throw new IllegalArgumentException("No eligible PICs");
        // Lock before reading the PIC tag. Never load or rewrite the contact or approval fields.
        var rows = jdbc.query("""
                SELECT id, notes FROM event_participants
                WHERE event_id = ? ORDER BY id FOR UPDATE
                """, (rs, index) -> new Assignment(rs.getLong(1), rs.getString(2)), eventId);
        var changed = new ArrayList<Assignment>();
        int matched = 0;
        for (var row : rows) {
            if (onlyUnassigned && !EventColumnService.extractPic(row.notes()).isBlank()) continue;
            String notes = EventColumnService.withPic(row.notes(), names.get(matched % names.size()));
            if (!notes.equals(row.notes())) changed.add(new Assignment(row.id(), notes));
            matched++;
        }
        if (!changed.isEmpty()) {
            var now = LocalDateTime.now();
            jdbc.batchUpdate("""
                    UPDATE event_participants SET notes = ?, updated_at = ?
                    WHERE event_id = ? AND id = ?
                    """, changed, 500, (statement, row) -> {
                statement.setString(1, row.notes());
                statement.setObject(2, now);
                statement.setLong(3, eventId);
                statement.setLong(4, row.id());
            });
        }
        // Keep the existing API contract even if a repeated split already has this rotation.
        return matched;
    }
}
