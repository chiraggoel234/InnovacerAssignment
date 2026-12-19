package com.example.memberhub.golden;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

@Repository
public class GoldenRepository {
    private final JdbcTemplate jdbc;

    public GoldenRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static final RowMapper<GoldenRow> MAPPER = (rs, i) -> {
        Timestamp lc = rs.getTimestamp("last_contact_at");
        int by = rs.getInt("birth_year");
        return new GoldenRow(
                rs.getString("tenant_id"), rs.getString("golden_id"), rs.getString("first_name"),
                rs.getString("last_name"), rs.getString("sex"), rs.wasNull() ? null : by,
                rs.getString("preferred_language"), rs.getString("phone"), rs.getString("care_manager"),
                rs.getString("risk_level"), split(rs.getString("open_gaps")), split(rs.getString("closed_gaps")),
                lc == null ? null : lc.toInstant(), rs.getString("last_contact_outcome"),
                rs.getString("outreach_consent"), rs.getString("enrollment_status"), split(rs.getString("source_ids")));
    };

    static List<String> split(String s) {
        return s == null || s.isEmpty() ? List.of() : Arrays.asList(s.split(","));
    }

    public Optional<GoldenRow> find(String tenant, String goldenId) {
        return jdbc.query("select * from golden_member where tenant_id = ? and golden_id = ?", MAPPER, tenant, goldenId)
                .stream().findFirst();
    }

    /** Resolves any source mbr_id (including ones merged away) to its golden record. */
    public Optional<GoldenRow> findByAnyId(String tenant, String mbrId) {
        return jdbc.query("select g.* from member_xref x join golden_member g on g.tenant_id = x.tenant_id and g.golden_id = x.golden_id where x.tenant_id = ? and x.mbr_id = ?",
                MAPPER, tenant, mbrId).stream().findFirst();
    }

    public String storedHash(String tenant, String goldenId) {
        List<String> h = jdbc.queryForList("select content_hash from golden_member where tenant_id = ? and golden_id = ?",
                String.class, tenant, goldenId);
        return h.isEmpty() ? null : h.get(0);
    }

    /** Writes the row only when its content changed, so re-ingest leaves updated_at untouched. Returns true if written. */
    public boolean upsert(GoldenRow g) {
        String hash = g.contentHash();
        String stored = storedHash(g.tenantId(), g.goldenId());
        if (hash.equals(stored)) return false;
        Object[] values = {
                g.firstName(), g.lastName(), g.sex(), g.birthYear(), g.preferredLanguage(), g.phone(), g.careManager(),
                g.riskLevel(), String.join(",", g.openGaps()), String.join(",", g.closedGaps()),
                g.lastContactAt() == null ? null : Timestamp.from(g.lastContactAt()), g.lastContactOutcome(),
                g.outreachConsent(), g.enrollmentStatus(), String.join(",", g.sourceIds()), hash,
                Timestamp.from(Instant.now()), g.tenantId(), g.goldenId()};
        if (stored == null) {
            jdbc.update("insert into golden_member (first_name, last_name, sex, birth_year, preferred_language, phone, care_manager, risk_level, open_gaps, closed_gaps, last_contact_at, last_contact_outcome, outreach_consent, enrollment_status, source_ids, content_hash, updated_at, tenant_id, golden_id) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", values);
        } else {
            jdbc.update("update golden_member set first_name=?, last_name=?, sex=?, birth_year=?, preferred_language=?, phone=?, care_manager=?, risk_level=?, open_gaps=?, closed_gaps=?, last_contact_at=?, last_contact_outcome=?, outreach_consent=?, enrollment_status=?, source_ids=?, content_hash=?, updated_at=? where tenant_id=? and golden_id=?", values);
        }
        return true;
    }
}
