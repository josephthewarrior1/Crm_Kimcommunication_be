package com.crm.util;

import java.util.Locale;
import java.util.Objects;

/** Shared display and matching rules for contacts, exports and filter choices. */
public final class ContactLabels {
    private ContactLabels() {}

    public static String normalizeIndustry(String value) {
        return industryFilterLabel(value).toLowerCase(Locale.ROOT);
    }

    public static String industryFilterLabel(String value) {
        String label = Objects.toString(value, "").replaceAll("(?U)\\s+", " ").trim()
                .replaceAll("\\s*/\\s*", "/");
        // Read-time aliases only: never reclassify ambiguous industries or update stored data.
        return switch (label.toLowerCase(Locale.ROOT)) {
            case "financial service", "financial services",
                    "financial services (banking/insurance/multifinance/fintech)" -> "Financial Services (Banking / Insurance / Multifinance / Fintech)";
            case "telecommunication", "telecommunications" -> "Telecommunication";
            case "mining/oil/gas" -> "Mining/Oil/Gas";
            case "manufacturing", "manufaktur" -> "Manufacturing";
            default -> label;
        };
    }

    public static String normalizeCity(String value) {
        return Objects.toString(value, "")
                .trim()
                .toUpperCase(Locale.ROOT)
                .replaceFirst("^(KABUPATEN|KOTA ADMINISTRASI|KOTA)\\s+", "")
                .replaceAll("[^A-Z0-9]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }
}
