package com.example.memberhub.api;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bulk exports for partners. Orchard pulls the SMS reminder snapshot once a day with an "export" key.
 * The existing member API and call list are untouched.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenant}")
public class ExportController {
    private static final Logger log = LoggerFactory.getLogger(ExportController.class);

    /** Snapshot days follow US Central, where the care managers and the 8:30 review run. Stamps stay UTC. */
    static final java.time.ZoneId SNAPSHOT_ZONE = java.time.ZoneId.of("America/Chicago");

    private final SmsExportService export;

    public ExportController(SmsExportService export) {
        this.export = export;
    }

    /**
     * Full daily CSV snapshot. The snapshot is fixed to a US Central day (default: today in Central; or as_of=YYYY-MM-DD),
     * so pulling the same snapshot again returns byte-identical CSV unless the underlying data changed.
     * Integrity travels in headers so the file itself stays identical: X-Export-Row-Count, X-Export-SHA256
     * (of the body), ETag, and X-Export-Generated-At (when this response was produced). Same snapshot date
     * with a different SHA-256 means the data changed between pulls (e.g. a revocation). Every pull is recomputed,
     * so a revocation is never held back to keep bytes identical, and every pull (served or refused) is logged
     * in export_pull with its checksum.
     */
    @GetMapping("/exports/sms-reminders.csv")
    public ResponseEntity<?> smsReminders(@PathVariable String tenant, @RequestParam(name = "as_of", required = false) String asOf,
                                          HttpServletRequest req) {
        Instant at = parse(asOf);
        String role = (String) req.getAttribute("auth.role");
        if (!export.enabled()) {
            export.recordRefusedPull(tenant, role, at, "export_disabled");
            return unavailable("export_disabled");
        }
        SmsExportService.Snapshot s = export.snapshot(tenant, at);
        String csv = SmsExportService.toCsv(s);
        String sha = SmsExportService.sha256(csv);
        export.recordTokens(tenant, s);
        export.recordPull(tenant, role, s, sha);
        log.info("sms export pulled tenant={} rows={} sha256={} excluded={}", tenant, s.rows().size(), sha, s.excluded());
        String day = at.atZone(SNAPSHOT_ZONE).toLocalDate().toString();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sms-reminders-" + tenant + "-" + day + ".csv\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.ETAG, "\"" + sha + "\"")
                .header("X-Export-Snapshot-Date", day)
                .header("X-Export-As-Of", at.toString())
                .header("X-Export-Row-Count", String.valueOf(s.rows().size()))
                .header("X-Export-SHA256", sha)
                .header("X-Export-Generated-At", Instant.now().toString())
                .body(csv);
    }

    public record ResolveRequest(String export_token) {}

    /** Admin only (path under /admin): map a token Orchard reports back (e.g. a STOP reply) to the golden record. */
    @PostMapping("/admin/export-tokens/resolve")
    public Map<String, Object> resolve(@PathVariable String tenant, @RequestBody ResolveRequest body) {
        String token = body == null || body.export_token() == null ? "" : body.export_token().trim();
        if (!token.matches("smx_[A-Za-z0-9_-]{22}")) throw new IllegalArgumentException("invalid_export_token");
        SmsExportService.Resolution r = export.resolve(tenant, token).orElseThrow(com.example.memberhub.web.ApiErrors.NotFound::new);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("export_token", token);
        out.put("golden_id", r.goldenId());
        out.put("issued_for", r.issuedFor());
        out.put("remapped_by_merge", r.remapped());
        return out;
    }

    /** Snapshot instant: start of today in US Central by default; as_of may be a Central date (YYYY-MM-DD) or an ISO instant. */
    private static Instant parse(String asOf) {
        try {
            if (asOf == null || asOf.isBlank()) return java.time.LocalDate.now(SNAPSHOT_ZONE).atStartOfDay(SNAPSHOT_ZONE).toInstant();
            if (asOf.length() == 10) return java.time.LocalDate.parse(asOf).atStartOfDay(SNAPSHOT_ZONE).toInstant();
            return Instant.parse(asOf);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("invalid_as_of");
        }
    }

    private static ResponseEntity<Map<String, String>> unavailable(String error) {
        return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", error));
    }
}
