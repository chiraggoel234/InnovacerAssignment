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

    private final SmsExportService export;

    public ExportController(SmsExportService export) {
        this.export = export;
    }

    /** Full daily CSV snapshot. Optional as_of (ISO instant) lets a pull be reproduced. */
    @GetMapping("/exports/sms-reminders.csv")
    public ResponseEntity<?> smsReminders(@PathVariable String tenant, @RequestParam(name = "as_of", required = false) String asOf,
                                          HttpServletRequest req) {
        if (!export.enabled()) return unavailable("export_disabled");
        if (!export.configured()) return unavailable("export_not_configured");
        Instant at = parse(asOf);
        SmsExportService.Snapshot s = export.snapshot(tenant, at);
        export.recordPull(tenant, (String) req.getAttribute("auth.role"), s);
        log.info("sms export pulled tenant={} rows={} excluded={}", tenant, s.rows().size(), s.excluded());
        String day = at.atZone(ZoneOffset.UTC).toLocalDate().toString();
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sms-reminders-" + tenant + "-" + day + ".csv\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("X-Export-As-Of", at.toString())
                .header("X-Export-Rows", String.valueOf(s.rows().size()))
                .body(SmsExportService.toCsv(s));
    }

    public record ResolveRequest(String export_token) {}

    /** Admin only (path under /admin): map a token Orchard reports back (e.g. a STOP reply) to the golden record. */
    @PostMapping("/admin/export-tokens/resolve")
    public Map<String, Object> resolve(@PathVariable String tenant, @RequestBody ResolveRequest body) {
        String token = body == null || body.export_token() == null ? "" : body.export_token().trim();
        if (!token.matches("smx_[A-Za-z0-9_-]{22}")) throw new IllegalArgumentException("invalid_export_token");
        String goldenId = export.resolve(tenant, token).orElseThrow(com.example.memberhub.web.ApiErrors.NotFound::new);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("export_token", token);
        out.put("golden_id", goldenId);
        return out;
    }

    private static Instant parse(String asOf) {
        if (asOf == null || asOf.isBlank()) return Instant.now();
        try {
            return Instant.parse(asOf);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("invalid_as_of");
        }
    }

    private static ResponseEntity<Map<String, String>> unavailable(String error) {
        return ResponseEntity.status(503).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", error));
    }
}
