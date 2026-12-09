package com.crm.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.UUID;

/** Connector bindings are mounted read-only, and indexed only by an authenticated native office. */
final class OfficeSyncRegistry {
    private static final JsonNode OFFICES = load();
    private static JsonNode load() {
        try {
            String path = System.getenv("TAGTOG_SHARED_SYNC_REGISTRY");
            if (path == null || path.isBlank()) throw new IllegalStateException();
            return new ObjectMapper().readTree(Path.of(path).toFile());
        } catch (Exception error) { throw new IllegalStateException("Missing local office sync registry"); }
    }
    static JsonNode office(long id) {
        JsonNode row = OFFICES.path(Long.toString(id));
        if (id <= 0 || !row.path("companyId").isIntegralNumber() || row.path("companyId").asLong()!=id)
            throw new com.crm.tagtog.TagtogException(403,"CONNECTOR_DISABLED","Connector unavailable for this office");
        return row;
    }
    static UUID dataset(long office, String name) {
        return UUID.fromString(office(office).required(name).textValue());
    }
    static String key(long office, String name) {
        String value = office(office).required(name).textValue();
        if (value == null || value.length() < 32) throw new IllegalStateException("Invalid office signing key");
        return value;
    }
}
