package com.example.memberhub.api;

import com.example.memberhub.golden.GoldenRow;

import java.util.LinkedHashMap;
import java.util.Map;

/** JSON shape of a golden record returned to agents. */
final class MemberView {
    private MemberView() {}

    static Map<String, Object> of(GoldenRow g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("golden_id", g.goldenId());
        m.put("source_ids", g.sourceIds());
        m.put("first_name", g.firstName());
        m.put("last_name", g.lastName());
        m.put("sex", g.sex());
        m.put("birth_year", g.birthYear());
        m.put("preferred_language", g.preferredLanguage());
        m.put("phone", formatPhone(g.phone()));
        m.put("care_manager", g.careManager());
        m.put("risk_level", g.riskLevel());
        m.put("open_gaps", g.openGaps());
        m.put("gaps_closed_by_claims", g.closedGaps());
        m.put("last_contact_at", g.lastContactAt() == null ? null : g.lastContactAt().toString());
        m.put("last_contact_outcome", g.lastContactOutcome());
        m.put("outreach_consent", g.outreachConsent());
        m.put("enrollment_status", g.enrollmentStatus());
        return m;
    }

    static String formatPhone(String digits) {
        if (digits == null || digits.length() != 10) return digits;
        return "(" + digits.substring(0, 3) + ") " + digits.substring(3, 6) + "-" + digits.substring(6);
    }
}
