package com.crm.integration;

import com.crm.domain.EventParticipant;
import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SourceRegistrationTimeTest {
    @Test void offsetsNormalizeToSameInstantAndWibCrossesTheCorrectDay(){
        var instant=SourceRegistrationTime.parse("2026-11-16T00:04:04.123456+07:00");
        assertEquals(Instant.parse("2026-11-15T17:04:04.123456Z"),instant);
        assertEquals(instant,SourceRegistrationTime.parse("2026-11-15T17:04:04.123456Z"));
        assertEquals(LocalDate.of(2026,11,16),instant.atZone(ZoneId.of("Asia/Jakarta")).toLocalDate());
        assertEquals(instant,SourceRegistrationTime.parse("2026-11-15T17:04:04.123456000Z"));
    }
    @Test void missingIsUnknownAndAmbiguousMalformedOrUnsupportedPrecisionIsRejected(){
        assertNull(SourceRegistrationTime.parse(null));
        for(String text:List.of("","2026-11-16T11:04:04","2026-11-16","2026-02-30T00:00:00Z","2026-11-16T11:04:04Z trailing","2026-11-16T11:04:04.123456001Z","2026-11-16T11:04:04+19:00")){
            var error=assertThrows(TagtogException.class,()->SourceRegistrationTime.parse(text),text);assertEquals(400,error.status);
        }
    }
    @Test void legacyBusinessSnapshotDoesNotGainTimestampOrChangeDates()throws Exception{
        var json=new ObjectMapper();var absent=registration(null);var withClock=registration("2026-11-16T11:04:04+07:00");
        assertEquals(SourceRegistrationTime.legacyRegistration(json,absent),SourceRegistrationTime.legacyRegistration(json,withClock));
        assertFalse(SourceRegistrationTime.legacyRegistration(json,withClock).has("registeredAt"));
        var p=EventParticipant.builder().id(1355L).requestedAt(LocalDateTime.parse("2026-11-16T18:04:04")).createdAt(LocalDateTime.parse("2026-11-16T18:04:04")).sourceRegisteredAt(SourceRegistrationTime.parse(withClock.registeredAt()).toString()).build();
        var encoded=new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).valueToTree(p);
        assertEquals("2026-11-16T04:04:04Z",encoded.path("sourceRegisteredAt").asText());
        assertEquals("2026-11-16T18:04:04",encoded.path("requestedAt").asText());assertEquals(p.getRequestedAt(),p.getCreatedAt());
        var decoded=json.readValue("{\"sourceRegisteredAt\":\"2000-01-01T00:00:00Z\"}",EventParticipant.class);assertNull(decoded.getSourceRegisteredAt());
    }
    @Test void sameInstantIsIdempotentAndMissingSourceCannotClearExistingProvenance(){
        var reg=registration("2026-11-16T11:04:04.123456+07:00");var instant=SourceRegistrationTime.parse(reg.registeredAt());
        assertFalse(ProjectConnectorService.sourceTimeNeeded(reg,Map.of("source_registered_at",OffsetDateTime.ofInstant(instant,ZoneOffset.UTC))));
        assertFalse(ProjectConnectorService.sourceTimeNeeded(reg,Map.of("source_registered_at",java.sql.Timestamp.from(instant))));
        assertTrue(ProjectConnectorService.sourceTimeNeeded(reg,Map.of()));
        assertFalse(ProjectConnectorService.sourceTimeNeeded(registration(null),Map.of("source_registered_at",instant)));
    }
    static ProjectConnectorRequest.Registration registration(String time){return new ProjectConnectorRequest.Registration(17L,17L,"Timestamp Fixture",null,null,null,null,null,"ACCEPTED",null,null,null,null,time);}
}
