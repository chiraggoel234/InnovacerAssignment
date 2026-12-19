package com.example.memberhub.api;

import com.example.memberhub.golden.GoldenRepository;
import com.example.memberhub.golden.GoldenRow;
import com.example.memberhub.golden.Nicknames;
import com.example.memberhub.ingest.RecordValidator;
import com.example.memberhub.web.ApiErrors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Agent-facing endpoints. Member identifiers and names travel in request bodies, never in URLs,
 * so they cannot leak through access logs, proxies or browser history.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenant}")
public class MemberController {
    private static final Set<String> OUTCOMES = Set.of("reached", "voicemail", "no_answer", "wrong_number", "declined");

    private final GoldenRepository repo;
    private final JdbcTemplate jdbc;
    private final CallListService callList;

    public MemberController(GoldenRepository repo, JdbcTemplate jdbc, CallListService callList) {
        this.repo = repo;
        this.jdbc = jdbc;
        this.callList = callList;
    }

    public record LookupRequest(String mbr_id) {}

    /** Lookup by any source mbr_id, including one that was merged into another golden record. */
    @PostMapping("/members/lookup")
    public Map<String, Object> lookup(@PathVariable String tenant, @RequestBody LookupRequest body) {
        String id = body == null || body.mbr_id() == null ? "" : body.mbr_id().trim();
        if (!RecordValidator.MBR_ID.matcher(id).matches()) throw new IllegalArgumentException("invalid_mbr_id");
        GoldenRow g = repo.findByAnyId(tenant, id).orElseThrow(ApiErrors.NotFound::new);
        Map<String, Object> out = MemberView.of(g);
        out.put("matched_id", id);
        return out;
    }

    public record SearchRequest(String name, Integer birth_year, String care_manager, Integer page, Integer size) {}

    /** Name search matches the start of first or last name; a nickname also finds the formal name. */
    @PostMapping("/members/search")
    public Map<String, Object> search(@PathVariable String tenant, @RequestBody SearchRequest body) {
        int page = Math.max(0, body.page() == null ? 0 : body.page());
        int size = clampSize(body.size());
        StringBuilder where = new StringBuilder(" from golden_member where tenant_id = ?");
        List<Object> args = new ArrayList<>(List.of(tenant));
        if (body.name() != null && !body.name().isBlank()) {
            String q = body.name().trim().toLowerCase(Locale.ROOT);
            where.append(" and (lower(first_name) like ? or lower(last_name) like ? or lower(first_name || ' ' || last_name) like ? or lower(first_name) = ?)");
            String like = q.replace("%", "").replace("_", "") + "%";
            args.addAll(List.of(like, like, like, Nicknames.canonical(q)));
        }
        if (body.birth_year() != null) {
            where.append(" and birth_year = ?");
            args.add(body.birth_year());
        }
        if (body.care_manager() != null && !body.care_manager().isBlank()) {
            where.append(" and care_manager = ?");
            args.add(body.care_manager());
        }
        if (args.size() == 1) throw new IllegalArgumentException("at_least_one_filter_required");
        Integer total = jdbc.queryForObject("select count(*)" + where, Integer.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add(page * size);
        List<Map<String, Object>> items = jdbc.query("select *" + where + " order by last_name, first_name, golden_id limit ? offset ?",
                GoldenRepository.MAPPER, pageArgs.toArray()).stream().map(MemberView::of).toList();
        return Map.of("page", page, "size", size, "total", total == null ? 0 : total, "items", items);
    }

    /** Care manager names are staff, not members, so they may appear in the query string. */
    @GetMapping("/call-list")
    public Map<String, Object> callList(@PathVariable String tenant,
                                        @RequestParam("care_manager") String careManager,
                                        @RequestParam(value = "as_of", required = false) String asOf,
                                        @RequestParam(value = "page", defaultValue = "0") int page,
                                        @RequestParam(value = "size", defaultValue = "25") Integer size) {
        Instant at;
        try {
            at = asOf == null ? Instant.now() : LocalDate.parse(asOf).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("invalid_as_of");
        }
        return callList.callList(tenant, careManager, at, Math.max(0, page), clampSize(size));
    }

    public record OutcomeRequest(String mbr_id, String outcome, String contacted_at, String consent, String idempotency_key) {}

    /**
     * Logs an outreach outcome (the vendor export does not accept them). Idempotent on idempotency_key.
     * The latest contact timestamp wins; a revoked consent always sticks.
     */
    @PostMapping("/outcomes")
    @Transactional
    public Map<String, Object> outcome(@PathVariable String tenant, @RequestBody OutcomeRequest body,
                                       @RequestHeader(value = "Idempotency-Key", required = false) String headerKey) {
        String key = headerKey != null ? headerKey : body.idempotency_key();
        if (key == null || key.isBlank() || key.length() > 128) throw new IllegalArgumentException("idempotency_key_required");
        if (!OUTCOMES.contains(body.outcome())) throw new IllegalArgumentException("invalid_outcome");
        if (body.consent() != null && !Set.of("granted", "revoked").contains(body.consent())) {
            throw new IllegalArgumentException("invalid_consent");
        }
        Instant at;
        try {
            at = Instant.parse(body.contacted_at());
        } catch (DateTimeParseException | NullPointerException e) {
            throw new IllegalArgumentException("invalid_contacted_at");
        }
        if (at.isAfter(Instant.now().plusSeconds(300))) throw new IllegalArgumentException("contacted_at_in_future");
        String id = body.mbr_id() == null ? "" : body.mbr_id().trim();
        GoldenRow g = repo.findByAnyId(tenant, id).orElseThrow(ApiErrors.NotFound::new);

        // Check first: a failed insert would abort the surrounding PostgreSQL transaction.
        // The unique constraint still guards against a concurrent retry with the same key.
        Integer seen = jdbc.queryForObject("select count(*) from contact_outcome where tenant_id = ? and idempotency_key = ?",
                Integer.class, tenant, key);
        boolean duplicate = seen != null && seen > 0;
        if (!duplicate) {
            jdbc.update("insert into contact_outcome (tenant_id, golden_id, outcome, contacted_at, consent_update, idempotency_key, created_at) values (?,?,?,?,?,?,?)",
                    tenant, g.goldenId(), body.outcome(), Timestamp.from(at), body.consent(), key, Timestamp.from(Instant.now()));
            GoldenRow updated = g;
            if (g.lastContactAt() == null || at.isAfter(g.lastContactAt())) updated = updated.withContact(at, body.outcome());
            if ("revoked".equals(body.consent())) updated = updated.withConsent("revoked");
            else if ("granted".equals(body.consent()) && "unknown".equals(updated.outreachConsent())) updated = updated.withConsent("granted");
            repo.upsert(updated);
            g = updated;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("duplicate", duplicate);
        out.put("member", MemberView.of(g));
        return out;
    }

    private static int clampSize(Integer size) {
        return size == null ? 25 : Math.max(1, Math.min(200, size));
    }
}
