package com.crm.integration;

import com.crm.tagtog.TagtogException;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

record ProjectImportRequest(UUID sourceDatasetId, long sourceProjectId, String name, String addOn,
                            LocalDate dateStart, LocalDate dateEnd, String destination, String expectedState) {
    static ProjectImportRequest parse(JsonNode body, boolean applying) {
        var fields = new HashSet<>(Set.of("sourceDatasetId", "sourceProjectId", "name", "addOn", "dateStart", "dateEnd", "destination"));
        if (applying) fields.add("expectedState");
        if (body == null || !body.isObject() || body.size() != fields.size() || !fields.stream().allMatch(body::has))
            throw invalid("Review one PMS project and its event type.");
        String key = body.path("sourceDatasetId").asText("");
        UUID dataset;
        try { dataset = UUID.fromString(key); }
        catch (IllegalArgumentException e) { throw invalid("Invalid PMS dataset."); }
        if (!dataset.toString().equals(key)) throw invalid("Invalid PMS dataset.");
        JsonNode id = body.path("sourceProjectId");
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0) throw invalid("Invalid PMS project ID.");
        String name = body.path("name").isTextual() ? body.path("name").textValue() : "";
        if (name.isBlank() || name.codePointCount(0, name.length()) > 255 || name.indexOf(0) >= 0)
            throw invalid("The PMS project needs an event name of 1–255 characters.");
        String addOn = body.path("addOn").isTextual() ? body.path("addOn").textValue().trim() : "";
        if (addOn.isBlank() || "-".equals(addOn) || addOn.codePointCount(0, addOn.length()) > 100 || addOn.indexOf(0) >= 0)
            throw invalid("Choose a PMS project with an event add-on.");
        LocalDate start = date(body.get("dateStart")), end = date(body.get("dateEnd"));
        if (start != null && end != null && start.isAfter(end)) throw invalid("The project end precedes its start.");
        String destination = body.path("destination").asText("");
        if (!Set.of("COMPANY", "PARTICIPANT", "AUTO").contains(destination)) throw invalid("Choose an event type.");
        String state = body.path("expectedState").asText("");
        if (applying && !state.matches("[0-9a-f]{64}")) throw invalid("Preview this project before confirming.");
        return new ProjectImportRequest(dataset, id.longValue(), name, addOn, start, end, destination, applying ? state : null);
    }

    private static LocalDate date(JsonNode value) {
        if (value.isNull()) return null;
        if (value.isTextual() && value.asText().matches("(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            try { return LocalDate.parse(value.textValue()); } catch (DateTimeParseException ignored) { }
        }
        throw invalid("Use a valid project date or leave it empty.");
    }

    private static TagtogException invalid(String message) {
        return new TagtogException(400, "PROJECT_IMPORT_INVALID", message);
    }
}
