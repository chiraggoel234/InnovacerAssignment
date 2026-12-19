package com.example.memberhub.ingest;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

/** Returns a reject reason code, or null when the record is usable. Reasons never contain record data. */
public final class RecordValidator {
    public static final Pattern MBR_ID = Pattern.compile("^SYN-M-\\d{6}$");
    static final Set<String> CONSENT = Set.of("granted", "revoked", "unknown");
    static final Set<String> ENROLLMENT = Set.of("active", "pending", "deceased");
    static final Set<String> RISK = Set.of("Low", "Moderate", "High", "Very High");

    private RecordValidator() {}

    public static String validateMember(JsonNode r, LocalDate snapshot) {
        if (r == null || !r.isObject()) return "not_an_object";
        String id = text(r, "mbr_id");
        if (id == null || id.isBlank()) return "missing_mbr_id";
        if (!MBR_ID.matcher(id.trim()).matches()) return "invalid_mbr_id";
        if (blank(r, "first_name") || blank(r, "last_name")) return "missing_name";
        JsonNode by = r.get("birth_year");
        if (by == null || !by.canConvertToInt() || by.asInt() < 1900 || by.asInt() > snapshot.getYear()) {
            return "invalid_birth_year";
        }
        if (!CONSENT.contains(text(r, "outreach_consent"))) return "invalid_outreach_consent";
        if (!ENROLLMENT.contains(text(r, "enrollment_status"))) return "invalid_enrollment_status";
        String risk = text(r, "risk_level");
        if (risk != null && !RISK.contains(risk)) return "invalid_risk_level";
        String lc = text(r, "last_contact_at");
        if (lc != null) {
            try {
                Instant.parse(lc);
            } catch (DateTimeParseException e) {
                return "invalid_last_contact_at";
            }
        }
        JsonNode gaps = r.get("open_gaps");
        if (gaps != null && !gaps.isNull() && !gaps.isArray()) return "invalid_open_gaps";
        return null;
    }

    public static String validateClaim(JsonNode r) {
        if (r == null || !r.isObject()) return "not_an_object";
        String id = text(r, "mbr_id");
        if (id == null || id.isBlank()) return "missing_mbr_id";
        if (!MBR_ID.matcher(id.trim()).matches()) return "invalid_mbr_id";
        if (blank(r, "code")) return "missing_code";
        try {
            LocalDate.parse(text(r, "service_date"));
            String rd = text(r, "received_date");
            if (rd != null) LocalDate.parse(rd);
        } catch (DateTimeParseException | NullPointerException e) {
            return "invalid_date";
        }
        return null;
    }

    static String text(JsonNode r, String field) {
        JsonNode n = r.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }

    private static boolean blank(JsonNode r, String field) {
        String t = text(r, field);
        return t == null || t.isBlank();
    }
}
