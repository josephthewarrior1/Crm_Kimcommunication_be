package com.crm.service;

import com.crm.domain.*;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Feed the same canonical JSON array into SHA-256 without retaining the contact directory or its JSON. */
final class EmsPreviewDigest {
    private static final ObjectMapper JSON = new ObjectMapper().disable(SerializationFeature.FLUSH_AFTER_WRITE_VALUE);
    private final MessageDigest hash;
    private final JsonGenerator json;

    EmsPreviewDigest(Event event, Object registrations) {
        try {
            hash = MessageDigest.getInstance("SHA-256");
            json = JSON.createGenerator(new DigestOutputStream(OutputStream.nullOutputStream(), hash));
            json.writeStartArray();
            for (Object field : Arrays.asList(event.getId(), event.getEmsEventId(), event.getEmsSource(),
                    event.getSyncDestination(), registrations)) json.writeObject(canonical(field));
            json.writeStartArray();
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Tidak dapat memverifikasi preview sync.", e);
        }
    }

    void contact(List<?> fields) {
        try {
            json.writeObject(canonical(fields));
        } catch (IOException e) {
            throw new IllegalStateException("Tidak dapat memverifikasi preview sync.", e);
        }
    }

    String finish(Event event, Object participants, Object matches, Object aliases, Object approvals) {
        try (json) {
            json.writeEndArray();
            for (Object field : Arrays.asList(participants, matches, aliases, approvals)) json.writeObject(canonical(field));
            if (event.getEmsSource() == EmsSource.TAGTOG) json.writeObject(canonical(event.getTagtogEmsDatasetId()));
            json.writeEndArray();
        } catch (IOException e) {
            throw new IllegalStateException("Tidak dapat memverifikasi preview sync.", e);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    static String fingerprint(Map<String, String> snapshot) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(canonical(snapshot));
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Tidak dapat memverifikasi preview sync.", e);
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, entry) -> sorted.put(String.valueOf(key), canonical(entry)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(EmsPreviewDigest::canonical).toList();
        if (value instanceof Enum<?> || value instanceof java.time.temporal.TemporalAccessor) return value.toString();
        return value;
    }
}
