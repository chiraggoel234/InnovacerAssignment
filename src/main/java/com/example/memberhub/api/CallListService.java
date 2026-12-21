package com.example.memberhub.api;

import com.example.memberhub.golden.GoldenRepository;
import com.example.memberhub.golden.GoldenRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Prioritised call list for one care manager.
 *
 * Never listed: consent revoked, deceased, pending enrollment, no open quality gap
 * (after claims), or reached within the cooldown window.
 * Score = risk (Very High 40 / High 30 / Moderate 20 / Low 10)
 *       + 10 per open quality gap
 *       + staleness (never contacted 15, else days since last contact / 6, capped at 15)
 *       - 15 when the last outcome was wrong_number (phone needs verifying first).
 * Ties: never/least recently contacted first, then golden_id.
 */
@Service
public class CallListService {
    private static final Map<String, Integer> RISK = Map.of("Very High", 40, "High", 30, "Moderate", 20, "Low", 10);

    private final JdbcTemplate jdbc;
    private final Set<String> measures;
    private final int cooldownDays;

    public CallListService(JdbcTemplate jdbc, @Value("${app.quality-measures}") String measures,
                           @Value("${app.reached-cooldown-days}") int cooldownDays) {
        this.jdbc = jdbc;
        this.measures = Set.of(measures.split(","));
        this.cooldownDays = cooldownDays;
    }

    public Map<String, Object> callList(String tenant, String careManager, Instant asOf, int page, int size) {
        List<GoldenRow> rows = jdbc.query("select * from golden_member where tenant_id = ? and care_manager = ?",
                GoldenRepository.MAPPER, tenant, careManager);
        Map<String, Integer> excluded = new TreeMap<>();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (GoldenRow g : rows) {
            String why = exclusion(g, asOf);
            if (why != null) {
                excluded.merge(why, 1, Integer::sum);
                continue;
            }
            entries.add(score(g, asOf));
        }
        entries.sort(Comparator.<Map<String, Object>>comparingInt(e -> -(Integer) e.get("priority_score"))
                .thenComparing(e -> (String) ((Map<?, ?>) e.get("member")).get("last_contact_at"),
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(e -> (String) ((Map<?, ?>) e.get("member")).get("golden_id")));
        for (int i = 0; i < entries.size(); i++) entries.get(i).put("rank", i + 1);

        int from = Math.min(page * size, entries.size());
        int to = Math.min(from + size, entries.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("care_manager", careManager);
        out.put("as_of", asOf.toString());
        out.put("page", page);
        out.put("size", size);
        out.put("total", entries.size());
        out.put("excluded", excluded);
        out.put("items", entries.subList(from, to));
        return out;
    }

    /** Call-list eligibility. The SMS export reuses this so the two can never drift apart. */
    public String exclusion(GoldenRow g, Instant asOf) {
        if ("revoked".equals(g.outreachConsent())) return "consent_revoked";
        if ("deceased".equals(g.enrollmentStatus())) return "deceased";
        if (!"active".equals(g.enrollmentStatus())) return "not_active_enrollment";
        if (g.openGaps().stream().noneMatch(measures::contains)) return "no_open_quality_gap";
        if ("reached".equals(g.lastContactOutcome()) && g.lastContactAt() != null
                && Duration.between(g.lastContactAt(), asOf).toDays() < cooldownDays) {
            return "reached_within_cooldown";
        }
        return null;
    }

    private Map<String, Object> score(GoldenRow g, Instant asOf) {
        List<String> reasons = new ArrayList<>();
        int risk = RISK.getOrDefault(g.riskLevel(), 0);
        reasons.add("risk " + g.riskLevel() + " +" + risk);
        long gaps = g.openGaps().stream().filter(measures::contains).count();
        int gapPts = (int) gaps * 10;
        reasons.add(gaps + " open gap(s) " + g.openGaps() + " +" + gapPts);
        int stale;
        if (g.lastContactAt() == null) {
            stale = 15;
            reasons.add("never contacted +15");
        } else {
            long days = Math.max(0, Duration.between(g.lastContactAt(), asOf).toDays());
            stale = (int) Math.min(15, days / 6);
            reasons.add(days + " days since last contact +" + stale);
        }
        int penalty = 0;
        if ("wrong_number".equals(g.lastContactOutcome())) {
            penalty = 15;
            reasons.add("last outcome wrong_number -15");
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("rank", 0);
        e.put("priority_score", risk + gapPts + stale - penalty);
        e.put("reasons", reasons);
        List<String> flags = new ArrayList<>();
        if ("unknown".equals(g.outreachConsent())) flags.add("ask_for_consent");
        if ("wrong_number".equals(g.lastContactOutcome())) flags.add("verify_phone");
        if (g.preferredLanguage() != null && !"en".equals(g.preferredLanguage())) flags.add("language_" + g.preferredLanguage());
        e.put("flags", flags);
        e.put("member", MemberView.of(g));
        return e;
    }
}
