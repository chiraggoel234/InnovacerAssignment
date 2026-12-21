package com.example.memberhub.api;

import com.example.memberhub.golden.GoldenRepository;
import com.example.memberhub.golden.GoldenRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.*;

/**
 * Daily SMS reminder snapshot for Orchard, built from golden records.
 *
 * Eligibility = exactly the call-list rules ({@link CallListService#exclusion}), so one person is one row
 * and the export can never disagree with the call list. Being on a call list does not block a text.
 * On top of that, a row needs a textable number: members whose last outcome was wrong_number are held
 * back (a text to a bad number reaches a stranger), as are members with no valid 10-digit phone.
 *
 * language is the member's recorded preference, never defaulted or mapped to a template: a member whose
 * language has no Orchard template (zh, vi) stays in with their real code (assumption: Orchard sends English).
 *
 * Minimum necessary fields (approved by compliance): opaque export_token (never mbr_id), first_name,
 * phone, language, measure_code (every open in-scope measure for the person, '|'-joined in the configured
 * order, e.g. CBP|GSD, because there is one row per person).
 */
@Service
public class SmsExportService {
    public static final List<String> COLUMNS = List.of("export_token", "first_name", "phone", "language", "measure_code");
    private static final String DEV_SECRET = "dev-export-token-secret";

    public record Row(String exportToken, String firstName, String phone, String language, String measureCode) {}

    public record Snapshot(Instant asOf, List<Row> rows, Map<String, Integer> excluded) {}

    private final JdbcTemplate jdbc;
    private final CallListService callList;
    private final boolean enabled;
    private final String configuredSecret;
    private volatile byte[] secret;
    private final List<String> measurePriority;

    public SmsExportService(JdbcTemplate jdbc, CallListService callList,
                            @Value("${app.sms-export.enabled}") boolean enabled,
                            @Value("${app.sms-export.token-secret}") String secret,
                            @Value("${app.sms-export.measure-priority}") String measurePriority) {
        this.jdbc = jdbc;
        this.callList = callList;
        this.enabled = enabled;
        // EXPORT_TOKEN_SECRET wins when set. Otherwise (or if it is the published dev value) the service
        // generates a random secret once and keeps it in app_secret, so tokens stay stable across restarts.
        this.configuredSecret = secret == null || secret.isBlank() || DEV_SECRET.equals(secret) ? null : secret;
        this.measurePriority = Arrays.stream(measurePriority.split(",")).map(String::trim).toList();
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean configured() {
        return true;
    }

    private byte[] secret() {
        byte[] s = secret;
        if (s != null) return s;
        synchronized (this) {
            if (secret == null) {
                String value = configuredSecret != null ? configuredSecret : storedSecret();
                secret = value.getBytes(StandardCharsets.UTF_8);
            }
            return secret;
        }
    }

    private String storedSecret() {
        List<String> found = jdbc.queryForList("select secret_value from app_secret where name = 'sms_export_token'", String.class);
        if (!found.isEmpty()) return found.get(0);
        byte[] random = new byte[32];
        new java.security.SecureRandom().nextBytes(random);
        try {
            jdbc.update("insert into app_secret (name, secret_value, created_at) values ('sms_export_token', ?, ?)",
                    Base64.getUrlEncoder().withoutPadding().encodeToString(random), java.sql.Timestamp.from(Instant.now()));
        } catch (org.springframework.dao.DuplicateKeyException raced) {
            // another instance created it first; use theirs
        }
        return jdbc.queryForObject("select secret_value from app_secret where name = 'sms_export_token'", String.class);
    }

    public Snapshot snapshot(String tenant, Instant asOf) {
        List<GoldenRow> golden = jdbc.query("select * from golden_member where tenant_id = ? order by golden_id",
                GoldenRepository.MAPPER, tenant);
        Map<String, Integer> excluded = new TreeMap<>();
        List<Row> rows = new ArrayList<>();
        for (GoldenRow g : golden) {
            String why = callList.exclusion(g, asOf);
            if (why == null && "wrong_number".equals(g.lastContactOutcome())) why = "phone_unverified_wrong_number";
            if (why == null && (g.phone() == null || !g.phone().matches("\\d{10}"))) why = "no_textable_phone";
            String measure = why == null ? measureCodes(g) : null;
            if (why == null && measure == null) why = "no_open_quality_gap";
            if (why != null) {
                excluded.merge(why, 1, Integer::sum);
                continue;
            }
            rows.add(new Row(token(tenant, g.goldenId()), g.firstName(), "+1" + g.phone(),
                    g.preferredLanguage() == null ? "" : g.preferredLanguage(), measure));   // as recorded, never defaulted
        }
        rows.sort(Comparator.comparing(Row::exportToken));   // stable order, unrelated to member IDs
        return new Snapshot(asOf, rows, excluded);
    }

    String measureCodes(GoldenRow g) {
        List<String> open = measurePriority.stream().filter(g.openGaps()::contains).toList();
        return open.isEmpty() ? null : String.join("|", open);
    }

    /** Stable opaque token: HMAC-SHA256(secret, tenant|golden_id), base64url, 128 bits. Not reversible without the secret. */
    public String token(String tenant, String goldenId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret(), "HmacSHA256"));
            byte[] h = mac.doFinal((tenant + "|" + goldenId).getBytes(StandardCharsets.UTF_8));
            return "smx_" + Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(h, 16));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("hmac_unavailable", e);
        }
    }

    /** Admin only: map a token Orchard sends back (opt-out, delivery failure) to its golden_id. */
    public Optional<String> resolve(String tenant, String token) {
        return jdbc.queryForList("select golden_id from golden_member where tenant_id = ?", String.class, tenant)
                .stream().filter(id -> token(tenant, id).equals(token)).findFirst();
    }

    public void recordPull(String tenant, String role, Snapshot s) {
        jdbc.update("insert into export_pull (tenant_id, export_name, role, as_of, rows_out, excluded, pulled_at) values (?, ?, ?, ?, ?, ?, ?)",
                tenant, "sms-reminders", role == null ? "unknown" : role, java.sql.Timestamp.from(s.asOf()),
                s.rows().size(), s.excluded().toString(), java.sql.Timestamp.from(Instant.now()));
    }

    public static String toCsv(Snapshot s) {
        StringBuilder sb = new StringBuilder(String.join(",", COLUMNS)).append("\r\n");
        for (Row r : s.rows()) {
            sb.append(cell(r.exportToken())).append(',').append(cell(r.firstName())).append(',')
              .append(r.phone()).append(',').append(cell(r.language())).append(',').append(cell(r.measureCode())).append("\r\n");
        }
        return sb.toString();
    }

    /** RFC 4180 quoting, plus a leading apostrophe on spreadsheet-formula characters (CSV injection). */
    static String cell(String v) {
        if (v == null) return "";
        if (!v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) v = "'" + v;
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            v = "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }
}
