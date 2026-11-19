package com.crm.integration;

import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;

/** The source clock is explicit and separate from all native CRM local/import dates. */
public final class SourceRegistrationTime {
    private SourceRegistrationTime() {}
    public static Instant parse(String value) {
        if (value == null) return null;
        try {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})")) throw new IllegalArgumentException();
            OffsetDateTime parsed=OffsetDateTime.parse(value,DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            if (parsed.getYear()<1 || parsed.getYear()>9999 || parsed.getNano()%1000!=0) throw new IllegalArgumentException();
            return parsed.toInstant();
        } catch (RuntimeException ex) {
            throw new TagtogException(400,"CONNECTOR_INVALID_SNAPSHOT","registeredAt must be an ISO timestamp with Z or an explicit offset and at most microsecond precision");
        }
    }
    static ObjectNode legacyRegistration(ObjectMapper json,ProjectConnectorRequest.Registration registration) {
        ObjectNode value=json.valueToTree(registration);
        value.remove("registeredAt");
        return value;
    }
}
