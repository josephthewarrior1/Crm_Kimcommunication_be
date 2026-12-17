package com.crm.controller;

import com.crm.domain.EventParticipantActivity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import static org.junit.jupiter.api.Assertions.*;

class ActivityClockTest {
    @Test
    @ResourceLock("java.util.TimeZone.default")
    void wibDayAndWireTimestampAreIndependentOfServerZone() throws Exception {
        var original = TimeZone.getDefault();
        try {
            for (String zone : new String[] {"UTC", "Asia/Jakarta"}) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                var day = LocalDate.of(2026, 12, 17);
                LocalDateTime start = EventParticipantController.reportMidnight(day);
                assertEquals(zone.equals("UTC") ? "2026-12-16T17:00" : "2026-12-17T00:00", start.toString());
                var activity = EventParticipantActivity.builder().createdAt(start.plusMinutes(1)).build();
                var json = new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                assertEquals("2026-12-16T17:01:00Z", json.readTree(json.writeValueAsString(activity)).get("createdAt").asText());
                assertEquals(start.plusDays(1), EventParticipantController.reportMidnight(day.plusDays(1)));
            }
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
