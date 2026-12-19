package com.example.memberhub.golden;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Rebuilds a tenant's golden records from everything staged. The build is a pure function of the
 * staged rows and logged outcomes, so running it again on the same input changes nothing.
 *
 * Matching (only inside a block of same normalised last name + birth year):
 *  - AUTO merge: same formal first name (after nickname mapping) AND same phone.
 *  - REVIEW only: same formal first name but different phone, or same phone but different first name.
 * Different birth years are never compared, so namesakes (e.g. three "Yolanda Villarreal") stay apart.
 *
 * Survivorship:
 *  - golden_id = mbr_id of the record carrying the formal first name, else the lowest mbr_id.
 *  - demographics from the survivor; last contact = latest event timestamp (sources + outcomes).
 *  - consent: revoked anywhere -> revoked; else granted if any granted; else unknown.
 *  - enrollment: deceased > active > pending. Risk: highest. Open gaps: union minus gaps closed by claims.
 *  - care manager: from the record with the latest contact; tie -> survivor.
 */
@Component
public class GoldenBuilder {
    private static final Logger log = LoggerFactory.getLogger(GoldenBuilder.class);
    static final String RULE_SELF = "source_id";
    static final String RULE_AUTO = "formal_name+last_name+birth_year+phone";
    private static final List<String> RISK_ORDER = List.of("Low", "Moderate", "High", "Very High");
    private static final List<String> ENROLLMENT_ORDER = List.of("pending", "active", "deceased");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final GoldenRepository repo;
    private final Set<String> qualityMeasures;

    public GoldenBuilder(JdbcTemplate jdbc, ObjectMapper mapper, GoldenRepository repo,
                         @Value("${app.quality-measures}") String measures) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.repo = repo;
        this.qualityMeasures = Set.of(measures.split(","));
    }

    record Src(String mbrId, LocalDate snapshot, String hash, String firstName, String lastName, String sex,
               Integer birthYear, String lang, String phone, String careManager, String risk, List<String> gaps,
               Instant lastContactAt, String lastOutcome, String consent, String enrollment) {}

    record Outcome(String goldenId, String outcome, Instant at, String consentUpdate) {}

    public record BuildStats(int golden, int written, int removed, int merges, int reviews) {}

    public BuildStats rebuild(String tenant) {
        // 1. Latest version of every source member; sticky flags across all versions.
        Map<String, Src> latest = new TreeMap<>();
        Set<String> everRevoked = new HashSet<>();
        Set<String> everDeceased = new HashSet<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "select mbr_id, snapshot_date, content_hash, payload from source_member where tenant_id = ?", tenant)) {
            Src s = parse(row);
            if ("revoked".equals(s.consent())) everRevoked.add(s.mbrId());
            if ("deceased".equals(s.enrollment())) everDeceased.add(s.mbrId());
            latest.merge(s.mbrId(), s, GoldenBuilder::newer);
        }

        // 2. Claims that close a quality-measure gap.
        Map<String, Set<String>> closedBy = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "select mbr_id, code from source_claim where tenant_id = ? and note = 'closes_gap'", tenant)) {
            String code = (String) row.get("code");
            if (qualityMeasures.contains(code)) {
                closedBy.computeIfAbsent((String) row.get("mbr_id"), k -> new TreeSet<>()).add(code);
            }
        }

        // 3. Blocking + matching with union-find.
        Map<String, String> parent = new HashMap<>();
        latest.keySet().forEach(id -> parent.put(id, id));
        Map<String, List<Src>> blocks = latest.values().stream().collect(Collectors.groupingBy(
                s -> Nicknames.normalize(s.lastName()) + "|" + s.birthYear(), TreeMap::new, Collectors.toList()));
        List<String[]> reviews = new ArrayList<>();
        for (List<Src> block : blocks.values()) {
            for (int i = 0; i < block.size(); i++) {
                for (int j = i + 1; j < block.size(); j++) {
                    Src a = block.get(i), b = block.get(j);
                    boolean sameName = Nicknames.canonical(a.firstName()).equals(Nicknames.canonical(b.firstName()));
                    boolean samePhone = a.phone() != null && a.phone().equals(b.phone());
                    if (sameName && samePhone) {
                        union(parent, a.mbrId(), b.mbrId());
                    } else if (sameName) {
                        reviews.add(pair(a, b, "same_name_and_birth_year_different_phone"));
                    } else if (samePhone) {
                        reviews.add(pair(a, b, "same_phone_last_name_birth_year_different_first_name"));
                    }
                }
            }
        }
        Map<String, List<Src>> clusters = new TreeMap<>();
        for (Src s : latest.values()) clusters.computeIfAbsent(find(parent, s.mbrId()), k -> new ArrayList<>()).add(s);

        // 4. Outcomes, re-pointed through the previous xref in case their golden id was merged away.
        Map<String, String> prevXref = new HashMap<>();
        jdbc.queryForList("select mbr_id, golden_id from member_xref where tenant_id = ?", tenant)
                .forEach(r -> prevXref.put((String) r.get("mbr_id"), (String) r.get("golden_id")));
        List<Outcome> outcomes = jdbc.query(
                "select golden_id, outcome, contacted_at, consent_update from contact_outcome where tenant_id = ?",
                (rs, i) -> new Outcome(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant(), rs.getString(4)), tenant);

        // 5. Survivorship.
        Map<String, String> xref = new TreeMap<>();
        Map<String, String> xrefRule = new HashMap<>();
        List<GoldenRow> rows = new ArrayList<>();
        List<Object[]> audits = new ArrayList<>();
        for (List<Src> cluster : clusters.values()) {
            cluster.sort(Comparator.comparing(Src::mbrId));
            Src survivor = cluster.stream().filter(s -> Nicknames.isFormal(s.firstName())).findFirst().orElse(cluster.get(0));
            Set<String> ids = cluster.stream().map(Src::mbrId).collect(Collectors.toCollection(TreeSet::new));
            List<Outcome> mine = outcomes.stream()
                    .filter(o -> ids.contains(o.goldenId()) || ids.contains(prevXref.getOrDefault(o.goldenId(), "")))
                    .toList();
            GoldenRow g = merge(tenant, survivor, cluster, mine, closedBy, everRevoked, everDeceased);
            rows.add(g);
            for (Src s : cluster) {
                xref.put(s.mbrId(), g.goldenId());
                xrefRule.put(s.mbrId(), s == survivor ? RULE_SELF : RULE_AUTO);
                if (s != survivor) audits.add(new Object[]{tenant, g.goldenId(), s.mbrId(), RULE_AUTO, conflicts(cluster, g)});
            }
        }

        // 6. Persist: only changed rows are written.
        int written = 0;
        for (GoldenRow g : rows) if (repo.upsert(g)) written++;
        Set<String> keep = rows.stream().map(GoldenRow::goldenId).collect(Collectors.toSet());
        int removed = 0;
        for (String id : jdbc.queryForList("select golden_id from golden_member where tenant_id = ?", String.class, tenant)) {
            if (!keep.contains(id)) {
                jdbc.update("delete from golden_member where tenant_id = ? and golden_id = ?", tenant, id);
                removed++;
            }
        }
        if (!xref.equals(prevXref)) {
            jdbc.update("delete from member_xref where tenant_id = ?", tenant);
            jdbc.batchUpdate("insert into member_xref (tenant_id, mbr_id, golden_id, match_rule) values (?,?,?,?)",
                    xref.entrySet().stream().map(e -> new Object[]{tenant, e.getKey(), e.getValue(), xrefRule.get(e.getKey())}).toList());
        }
        Timestamp now = Timestamp.from(Instant.now());
        for (Object[] a : audits) {
            Integer n = jdbc.queryForObject("select count(*) from merge_audit where tenant_id = ? and golden_id = ? and merged_mbr_id = ?",
                    Integer.class, a[0], a[1], a[2]);
            if (n == 0) jdbc.update("insert into merge_audit (tenant_id, golden_id, merged_mbr_id, match_rule, conflicts, created_at) values (?,?,?,?,?,?)",
                    a[0], a[1], a[2], a[3], a[4], now);
        }
        for (String[] r : reviews) {
            Integer n = jdbc.queryForObject("select count(*) from match_review where tenant_id = ? and mbr_id_a = ? and mbr_id_b = ?",
                    Integer.class, tenant, r[0], r[1]);
            if (n == 0) jdbc.update("insert into match_review (tenant_id, mbr_id_a, mbr_id_b, reason, status, created_at) values (?,?,?,?,'OPEN',?)",
                    tenant, r[0], r[1], r[2], now);
        }
        BuildStats stats = new BuildStats(rows.size(), written, removed, audits.size(), reviews.size());
        log.info("golden build tenant={} golden={} written={} removed={} merges={} reviews={}",
                tenant, stats.golden(), stats.written(), stats.removed(), stats.merges(), stats.reviews());
        return stats;
    }

    private GoldenRow merge(String tenant, Src survivor, List<Src> cluster, List<Outcome> outcomes,
                            Map<String, Set<String>> closedBy, Set<String> everRevoked, Set<String> everDeceased) {
        // Latest contact event across sources and logged outcomes.
        Instant lastAt = null;
        String lastOutcome = null;
        Src latestContactSrc = survivor;
        for (Src s : cluster) {
            if (s.lastContactAt() != null && (lastAt == null || s.lastContactAt().isAfter(lastAt))) {
                lastAt = s.lastContactAt();
                lastOutcome = s.lastOutcome();
                latestContactSrc = s;
            }
        }
        if (survivor.lastContactAt() != null && survivor.lastContactAt().equals(lastAt)) latestContactSrc = survivor;
        for (Outcome o : outcomes) {
            if (lastAt == null || o.at().isAfter(lastAt)) {
                lastAt = o.at();
                lastOutcome = o.outcome();
            }
        }

        boolean revoked = cluster.stream().anyMatch(s -> everRevoked.contains(s.mbrId()))
                || outcomes.stream().anyMatch(o -> "revoked".equals(o.consentUpdate()));
        boolean granted = cluster.stream().anyMatch(s -> "granted".equals(s.consent()))
                || outcomes.stream().anyMatch(o -> "granted".equals(o.consentUpdate()));
        String consent = revoked ? "revoked" : granted ? "granted" : "unknown";

        String enrollment = cluster.stream().anyMatch(s -> everDeceased.contains(s.mbrId())) ? "deceased"
                : cluster.stream().map(Src::enrollment).max(Comparator.comparingInt(ENROLLMENT_ORDER::indexOf)).orElse("pending");
        String risk = cluster.stream().map(Src::risk).filter(Objects::nonNull)
                .max(Comparator.comparingInt(RISK_ORDER::indexOf)).orElse(null);

        Set<String> closed = new TreeSet<>();
        Set<String> open = new TreeSet<>();
        for (Src s : cluster) {
            open.addAll(s.gaps());
            closed.addAll(closedBy.getOrDefault(s.mbrId(), Set.of()));
        }
        closed.retainAll(open);
        open.removeAll(closed);

        return new GoldenRow(tenant, survivor.mbrId(), survivor.firstName(), survivor.lastName(), survivor.sex(),
                survivor.birthYear(), survivor.lang(), survivor.phone(), latestContactSrc.careManager(), risk,
                List.copyOf(open), List.copyOf(closed), lastAt, lastOutcome, consent, enrollment,
                cluster.stream().map(Src::mbrId).sorted().toList());
    }

    /** Field-level disagreements inside a merged cluster, for the audit trail. */
    private static String conflicts(List<Src> cluster, GoldenRow g) {
        List<String> out = new ArrayList<>();
        diff(out, "care_manager", cluster.stream().map(Src::careManager), g.careManager());
        diff(out, "risk_level", cluster.stream().map(Src::risk), g.riskLevel());
        diff(out, "outreach_consent", cluster.stream().map(Src::consent), g.outreachConsent());
        diff(out, "enrollment_status", cluster.stream().map(Src::enrollment), g.enrollmentStatus());
        diff(out, "preferred_language", cluster.stream().map(Src::lang), g.preferredLanguage());
        diff(out, "sex", cluster.stream().map(Src::sex), g.sex());
        diff(out, "first_name", cluster.stream().map(Src::firstName), g.firstName());
        return out.isEmpty() ? "none" : String.join("; ", out);
    }

    private static void diff(List<String> out, String field, java.util.stream.Stream<String> values, String chosen) {
        Set<String> distinct = values.map(v -> v == null ? "null" : v).collect(Collectors.toCollection(TreeSet::new));
        if (distinct.size() > 1) out.add(field + ": " + String.join(" | ", distinct) + " -> " + chosen);
    }

    private static Src newer(Src a, Src b) {
        int c = a.snapshot().compareTo(b.snapshot());
        if (c != 0) return c > 0 ? a : b;
        Instant la = a.lastContactAt(), lb = b.lastContactAt();
        if (la != null && lb != null && !la.equals(lb)) return la.isAfter(lb) ? a : b;
        if (la != null && lb == null) return a;
        if (lb != null && la == null) return b;
        return a.hash().compareTo(b.hash()) >= 0 ? a : b;
    }

    private static String[] pair(Src a, Src b, String reason) {
        return a.mbrId().compareTo(b.mbrId()) < 0
                ? new String[]{a.mbrId(), b.mbrId(), reason}
                : new String[]{b.mbrId(), a.mbrId(), reason};
    }

    private static String find(Map<String, String> p, String x) {
        while (!p.get(x).equals(x)) {
            p.put(x, p.get(p.get(x)));
            x = p.get(x);
        }
        return x;
    }

    private static void union(Map<String, String> p, String a, String b) {
        String ra = find(p, a), rb = find(p, b);
        if (!ra.equals(rb)) {
            if (ra.compareTo(rb) < 0) p.put(rb, ra); else p.put(ra, rb);
        }
    }

    private Src parse(Map<String, Object> row) {
        try {
            JsonNode r = mapper.readTree((String) row.get("payload"));
            List<String> gaps = new ArrayList<>();
            r.path("open_gaps").forEach(n -> gaps.add(n.asText().trim()));
            String lc = txt(r, "last_contact_at");
            Object snap = row.get("snapshot_date");
            LocalDate snapshot = snap instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.parse(snap.toString());
            return new Src((String) row.get("mbr_id"), snapshot, (String) row.get("content_hash"),
                    txt(r, "first_name").trim(), txt(r, "last_name").trim(), txt(r, "sex"),
                    r.path("birth_year").asInt(), txt(r, "preferred_language"), digits(txt(r, "phone")),
                    txt(r, "care_manager"), txt(r, "risk_level"), gaps,
                    lc == null ? null : Instant.parse(lc), txt(r, "last_contact_outcome"),
                    txt(r, "outreach_consent"), txt(r, "enrollment_status"));
        } catch (IOException e) {
            throw new IllegalStateException("staged payload unreadable", e);
        }
    }

    private static String txt(JsonNode r, String f) {
        JsonNode n = r.get(f);
        return n == null || n.isNull() ? null : n.asText();
    }

    /** Keeps digits only; 10-digit US numbers are the only accepted shape. */
    static String digits(String phone) {
        if (phone == null) return null;
        String d = phone.replaceAll("\\D", "");
        if (d.length() == 11 && d.startsWith("1")) d = d.substring(1);
        return d.length() == 10 ? d : null;
    }
}
