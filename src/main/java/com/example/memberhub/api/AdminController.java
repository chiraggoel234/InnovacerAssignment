package com.example.memberhub.api;

import com.example.memberhub.ingest.IngestService;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Admin: trigger ingest, and see runs, counts, rejects, merges and the review queue.
 * Nothing here returns member names or reject payloads: rejects are listed by file, index and reason.
 */
@RestController
public class AdminController {
    private final JdbcTemplate jdbc;
    private final IngestService ingest;

    public AdminController(JdbcTemplate jdbc, IngestService ingest) {
        this.jdbc = jdbc;
        this.ingest = ingest;
    }

    /** Starts a run, or resumes the last unfinished one. fail_after_units is a demo hook for resumability. */
    @PostMapping("/api/v1/tenants/{tenant}/admin/ingest")
    public IngestService.RunSummary runIngest(@PathVariable String tenant,
                                              @RequestParam(value = "fail_after_units", required = false) Integer failAfter) {
        return ingest.ingest(tenant, failAfter);
    }

    @GetMapping("/api/v1/tenants/{tenant}/admin/status")
    public Map<String, Object> status(@PathVariable String tenant) {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("source_member_rows", count("select count(*) from source_member where tenant_id = ?", tenant));
        counts.put("source_member_ids", count("select count(distinct mbr_id) from source_member where tenant_id = ?", tenant));
        counts.put("golden_members", count("select count(*) from golden_member where tenant_id = ?", tenant));
        counts.put("merged_source_ids", count("select count(*) from merge_audit where tenant_id = ?", tenant));
        counts.put("open_match_reviews", count("select count(*) from match_review where tenant_id = ? and status = 'OPEN'", tenant));
        counts.put("rejects", count("select count(*) from ingest_reject where tenant_id = ?", tenant));
        counts.put("claims", count("select count(*) from source_claim where tenant_id = ?", tenant));
        counts.put("claims_without_member", count("select count(*) from source_claim c where c.tenant_id = ? and not exists (select 1 from member_xref x where x.tenant_id = c.tenant_id and x.mbr_id = c.mbr_id)", tenant));
        counts.put("consent_revoked", count("select count(*) from golden_member where tenant_id = ? and outreach_consent = 'revoked'", tenant));
        counts.put("outcomes_logged", count("select count(*) from contact_outcome where tenant_id = ?", tenant));

        List<Map<String, Object>> runs = jdbc.queryForList(
                "select id, status, started_at, finished_at, units_done, records_seen, records_new, records_unchanged, rejects_new, error_code from ingest_run where tenant_id = ? order by started_at desc limit 20", tenant);
        List<Map<String, Object>> rejects = jdbc.queryForList(
                "select source_unit, record_index, reason, created_at from ingest_reject where tenant_id = ? order by id", tenant);
        List<Map<String, Object>> merges = jdbc.queryForList(
                "select golden_id, merged_mbr_id, match_rule, conflicts from merge_audit where tenant_id = ? order by golden_id", tenant);
        List<Map<String, Object>> reviews = jdbc.queryForList(
                "select mbr_id_a, mbr_id_b, reason, status from match_review where tenant_id = ? order by mbr_id_a", tenant);

        Map<String, Object> metrics = new LinkedHashMap<>();
        List<Timestamp> lastDone = jdbc.queryForList(
                "select finished_at from ingest_run where tenant_id = ? and status = 'COMPLETED' order by finished_at desc limit 1", Timestamp.class, tenant);
        metrics.put("last_completed_ingest", lastDone.isEmpty() ? null : lastDone.get(0).toInstant().toString());
        metrics.put("ingest_lag_seconds", lastDone.isEmpty() ? null : Duration.between(lastDone.get(0).toInstant(), Instant.now()).toSeconds());
        metrics.put("last_run_status", runs.isEmpty() ? null : runs.get(0).get("status"));
        metrics.put("reject_total", counts.get("rejects"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenant);
        out.put("metrics", metrics);
        out.put("counts", counts);
        out.put("runs", runs);
        out.put("rejects", rejects);
        out.put("merges", merges);
        out.put("match_reviews", reviews);
        return out;
    }

    /**
     * Public, unauthenticated status: aggregate counts, run history, rejects by reason and metrics
     * for every tenant. Contains no member identifiers or names, so it is safe to expose.
     */
    @GetMapping("/status.json")
    public Map<String, Object> publicStatus() {
        Map<String, Object> tenants = new LinkedHashMap<>();
        for (String tenant : jdbc.queryForList("select distinct tenant_id from ingest_run order by tenant_id", String.class)) {
            Map<String, Object> full = status(tenant);
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("metrics", full.get("metrics"));
            t.put("counts", full.get("counts"));
            t.put("rejects_by_reason", jdbc.queryForList(
                    "select source_unit, reason, count(*) as records from ingest_reject where tenant_id = ? group by source_unit, reason order by source_unit, reason", tenant));
            t.put("runs", full.get("runs"));
            tenants.put(tenant, t);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("service", "member-hub");
        out.put("note", "Aggregates only. Member endpoints and /admin/{tenant} require an API key.");
        out.put("tenants", tenants);
        return out;
    }

    /** Public admin/status view for a browser: the same aggregates as /status.json, no sign-in, no member data. */
    @GetMapping(value = "/status", produces = MediaType.TEXT_HTML_VALUE)
    public String publicStatusPage() {
        Map<String, Object> s = publicStatus();
        StringBuilder h = new StringBuilder(head("member-hub status"));
        h.append("<h1>member-hub: public status</h1>")
         .append("<p>Aggregates only: no member identifiers or names. Health: <a href=\"/healthz\">/healthz</a> · ")
         .append("Readiness: <a href=\"/readyz\">/readyz</a> · JSON: <a href=\"/status.json\">/status.json</a>. ")
         .append("Member endpoints and the full admin view (/admin/{tenant}, with merges and review queue) need an API key.</p>");
        Map<?, ?> tenants = (Map<?, ?>) s.get("tenants");
        if (tenants.isEmpty()) h.append("<p>No ingest has run yet.</p>");
        tenants.forEach((tenant, v) -> {
            Map<?, ?> t = (Map<?, ?>) v;
            h.append("<h2>Tenant: ").append(esc(tenant)).append("</h2>");
            h.append("<h3>Metrics</h3>").append(kv((Map<?, ?>) t.get("metrics")));
            h.append("<h3>Counts</h3>").append(kv((Map<?, ?>) t.get("counts")));
            h.append("<h3>Rejects by reason</h3>").append(table((List<?>) t.get("rejects_by_reason")));
            h.append("<h3>Ingest runs</h3>").append(table((List<?>) t.get("runs")));
        });
        return h.append("</body></html>").toString();
    }

    private static String head(String title) {
        return "<!doctype html><html><head><meta charset=utf-8><title>" + esc(title) + "</title><style>"
                + "body{font:14px system-ui,sans-serif;margin:24px;color:#222}table{border-collapse:collapse;margin:8px 0 24px}"
                + "td,th{border:1px solid #ccc;padding:4px 8px;text-align:left;vertical-align:top}th{background:#f3f3f3}"
                + "h1{font-size:20px}h2{font-size:17px;margin-top:28px}h3{font-size:15px;margin-top:20px}</style></head><body>";
    }

    @GetMapping(value = "/admin/{tenant}", produces = MediaType.TEXT_HTML_VALUE)
    public String page(@PathVariable String tenant) {
        Map<String, Object> s = status(tenant);
        StringBuilder h = new StringBuilder(head("member-hub admin"));
        h.append("<h1>member-hub admin: ").append(esc(tenant)).append("</h1>");
        h.append("<h2>Metrics</h2>").append(kv((Map<?, ?>) s.get("metrics")));
        h.append("<h2>Counts</h2>").append(kv((Map<?, ?>) s.get("counts")));
        for (String section : List.of("runs", "rejects", "merges", "match_reviews")) {
            h.append("<h2>").append(section.replace('_', ' ')).append("</h2>");
            h.append(table((List<?>) s.get(section)));
        }
        h.append("<p>JSON: GET /api/v1/tenants/").append(esc(tenant)).append("/admin/status</p></body></html>");
        return h.toString();
    }

    private int count(String sql, String tenant) {
        Integer n = jdbc.queryForObject(sql, Integer.class, tenant);
        return n == null ? 0 : n;
    }

    private static String kv(Map<?, ?> m) {
        StringBuilder b = new StringBuilder("<table>");
        m.forEach((k, v) -> b.append("<tr><th>").append(esc(k)).append("</th><td>").append(esc(v)).append("</td></tr>"));
        return b.append("</table>").toString();
    }

    private static String table(List<?> rows) {
        if (rows.isEmpty()) return "<p>none</p>";
        StringBuilder b = new StringBuilder("<table><tr>");
        Map<?, ?> first = (Map<?, ?>) rows.get(0);
        first.keySet().forEach(k -> b.append("<th>").append(esc(k)).append("</th>"));
        b.append("</tr>");
        for (Object r : rows) {
            b.append("<tr>");
            ((Map<?, ?>) r).values().forEach(v -> b.append("<td>").append(esc(v)).append("</td>"));
            b.append("</tr>");
        }
        return b.append("</table>").toString();
    }

    private static String esc(Object o) {
        return o == null ? "" : HtmlUtils.htmlEscape(o.toString());
    }
}
