package com.example.memberhub.ingest;

import com.example.memberhub.golden.GoldenBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resumable, idempotent ingest.
 *
 * Work is split into units: each member export page, the claims file and the golden build.
 * Each unit is staged and checkpointed in one transaction. A run that stops partway stays
 * RUNNING/FAILED; the next call resumes it and skips units already checkpointed. Staging skips
 * rows whose content hash is already stored, so re-ingesting the same files adds nothing.
 */
@Service
public class IngestService {
    private static final Logger log = LoggerFactory.getLogger(IngestService.class);
    public static final Pattern TENANT = Pattern.compile("^[a-z0-9][a-z0-9-]{0,62}$");
    private static final Pattern NEXT_PAGE = Pattern.compile("[?&]page=(\\d+)");
    static final String GOLDEN_UNIT = "golden-build";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final GoldenBuilder golden;
    private final Path dataDir;
    private final Map<String, Object> tenantLocks = new ConcurrentHashMap<>();

    public IngestService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper, GoldenBuilder golden,
                         @Value("${app.data-dir}") String dataDir) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.golden = golden;
        this.dataDir = Path.of(dataDir);
    }

    /** Thrown on purpose by the failure-injection hook, to demonstrate resume. */
    public static class SimulatedCrash extends RuntimeException {
        public SimulatedCrash() { super("simulated crash"); }
    }

    public record RunSummary(String runId, String status, boolean resumed, int unitsProcessedThisCall,
                             int unitsSkipped, int recordsSeen, int recordsNew, int recordsUnchanged, int rejectsNew) {}

    /**
     * @param failAfterUnits if not null, stop with an error after this many units are processed in
     *                       this call (test and demo hook for resumability).
     */
    public RunSummary ingest(String tenant, Integer failAfterUnits) {
        if (!TENANT.matcher(tenant).matches()) throw new IllegalArgumentException("invalid tenant");
        Path dir = dataDir.resolve(tenant);
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException("no export folder for tenant");

        synchronized (tenantLocks.computeIfAbsent(tenant, t -> new Object())) {
            List<String> open = jdbc.queryForList(
                    "select id from ingest_run where tenant_id = ? and status in ('RUNNING','FAILED') order by started_at desc",
                    String.class, tenant);
            boolean resumed = !open.isEmpty();
            String runId = resumed ? open.get(0) : UUID.randomUUID().toString();
            if (resumed) {
                jdbc.update("update ingest_run set status = 'RUNNING', error_code = null where id = ?", runId);
            } else {
                jdbc.update("insert into ingest_run (id, tenant_id, status, started_at) values (?, ?, 'RUNNING', ?)",
                        runId, tenant, now());
            }
            log.info("ingest started tenant={} run={} resumed={}", tenant, runId, resumed);

            int processed = 0;
            int skipped = 0;
            try {
                for (Path file : memberPages(dir)) {
                    if (done(runId, file.getFileName().toString())) { skipped++; continue; }
                    maybeCrash(failAfterUnits, processed);
                    stageMemberPage(tenant, runId, file);
                    processed++;
                }
                Path claims = dir.resolve("recent_claims.json");
                if (Files.exists(claims)) {
                    if (done(runId, claims.getFileName().toString())) {
                        skipped++;
                    } else {
                        maybeCrash(failAfterUnits, processed);
                        stageClaims(tenant, runId, claims);
                        processed++;
                    }
                }
                if (done(runId, GOLDEN_UNIT)) {
                    skipped++;
                } else {
                    maybeCrash(failAfterUnits, processed);
                    tx.executeWithoutResult(s -> {
                        golden.rebuild(tenant);
                        checkpoint(runId, GOLDEN_UNIT, null);
                    });
                    processed++;
                }
                jdbc.update("update ingest_run set status = 'COMPLETED', finished_at = ? where id = ?", now(), runId);
                log.info("ingest completed tenant={} run={} unitsProcessed={} unitsSkipped={}", tenant, runId, processed, skipped);
            } catch (RuntimeException e) {
                jdbc.update("update ingest_run set status = 'FAILED', error_code = ? where id = ?",
                        e.getClass().getSimpleName(), runId);
                // Exception class only: messages can carry record contents.
                log.warn("ingest failed tenant={} run={} error={}", tenant, runId, e.getClass().getSimpleName());
                throw e;
            }
            Map<String, Object> run = jdbc.queryForMap("select * from ingest_run where id = ?", runId);
            return new RunSummary(runId, "COMPLETED", resumed, processed, skipped,
                    ((Number) run.get("records_seen")).intValue(), ((Number) run.get("records_new")).intValue(),
                    ((Number) run.get("records_unchanged")).intValue(), ((Number) run.get("rejects_new")).intValue());
        }
    }

    private static void maybeCrash(Integer failAfterUnits, int processed) {
        if (failAfterUnits != null && processed >= failAfterUnits) throw new SimulatedCrash();
    }

    /** Follows next_page links the same way a client of GET /v1/members?page=N would. */
    List<Path> memberPages(Path dir) {
        List<Path> pages = new ArrayList<>();
        Path current = dir.resolve("members_page_1.json");
        while (current != null && Files.exists(current) && !pages.contains(current)) {
            pages.add(current);
            JsonNode next = read(current).get("next_page");
            current = null;
            if (next != null && !next.isNull()) {
                Matcher m = NEXT_PAGE.matcher(next.asText());
                if (m.find()) current = dir.resolve("members_page_" + m.group(1) + ".json");
            }
        }
        return pages;
    }

    private void stageMemberPage(String tenant, String runId, Path file) {
        String unit = file.getFileName().toString();
        JsonNode root = read(file);
        LocalDate snapshot = LocalDate.parse(root.path("snapshot_date").asText());
        JsonNode data = root.path("data");
        tx.executeWithoutResult(s -> {
            int seen = 0, added = 0, same = 0, rejects = 0;
            for (int i = 0; i < data.size(); i++) {
                JsonNode r = data.get(i);
                seen++;
                String hash = Hashing.hashNode(r);
                String reason = RecordValidator.validateMember(r, snapshot);
                if (reason != null) {
                    rejects += reject(tenant, runId, unit, i, reason, hash, r);
                    continue;
                }
                String mbrId = r.get("mbr_id").asText().trim();
                Integer exists = jdbc.queryForObject(
                        "select count(*) from source_member where tenant_id = ? and mbr_id = ? and content_hash = ?",
                        Integer.class, tenant, mbrId, hash);
                if (exists != null && exists > 0) { same++; continue; }
                jdbc.update("insert into source_member (tenant_id, mbr_id, content_hash, snapshot_date, source_unit, payload, staged_at) values (?,?,?,?,?,?,?)",
                        tenant, mbrId, hash, snapshot, unit, Hashing.canonicalJson(r), now());
                added++;
            }
            bump(runId, seen, added, same, rejects);
            checkpoint(runId, unit, Hashing.sha256(root.toString()));
            log.info("unit staged run={} unit={} seen={} new={} unchanged={} rejects={}", runId, unit, seen, added, same, rejects);
        });
    }

    private void stageClaims(String tenant, String runId, Path file) {
        String unit = file.getFileName().toString();
        JsonNode root = read(file);
        JsonNode data = root.path("data");
        tx.executeWithoutResult(s -> {
            int seen = 0, added = 0, same = 0, rejects = 0;
            for (int i = 0; i < data.size(); i++) {
                JsonNode r = data.get(i);
                seen++;
                String hash = Hashing.hashNode(r);
                String reason = RecordValidator.validateClaim(r);
                if (reason != null) {
                    rejects += reject(tenant, runId, unit, i, reason, hash, r);
                    continue;
                }
                Integer exists = jdbc.queryForObject(
                        "select count(*) from source_claim where tenant_id = ? and claim_hash = ?", Integer.class, tenant, hash);
                if (exists != null && exists > 0) { same++; continue; }
                String rd = RecordValidator.text(r, "received_date");
                jdbc.update("insert into source_claim (tenant_id, claim_hash, mbr_id, code, service_date, received_date, note, staged_at) values (?,?,?,?,?,?,?,?)",
                        tenant, hash, r.get("mbr_id").asText().trim(), r.get("code").asText().trim(),
                        LocalDate.parse(r.get("service_date").asText()), rd == null ? null : LocalDate.parse(rd),
                        RecordValidator.text(r, "note"), now());
                added++;
            }
            bump(runId, seen, added, same, rejects);
            checkpoint(runId, unit, Hashing.sha256(root.toString()));
            log.info("unit staged run={} unit={} seen={} new={} unchanged={} rejects={}", runId, unit, seen, added, same, rejects);
        });
    }

    private int reject(String tenant, String runId, String unit, int index, String reason, String hash, JsonNode r) {
        Integer exists = jdbc.queryForObject(
                "select count(*) from ingest_reject where tenant_id = ? and payload_hash = ?", Integer.class, tenant, hash);
        if (exists != null && exists > 0) return 0;
        jdbc.update("insert into ingest_reject (tenant_id, run_id, source_unit, record_index, reason, payload_hash, payload, created_at) values (?,?,?,?,?,?,?,?)",
                tenant, runId, unit, index, reason, hash, r == null ? "null" : r.toString(), now());
        return 1;
    }

    private void bump(String runId, int seen, int added, int same, int rejects) {
        jdbc.update("update ingest_run set units_done = units_done + 1, records_seen = records_seen + ?, records_new = records_new + ?, records_unchanged = records_unchanged + ?, rejects_new = rejects_new + ? where id = ?",
                seen, added, same, rejects, runId);
    }

    private boolean done(String runId, String unit) {
        Integer n = jdbc.queryForObject("select count(*) from ingest_checkpoint where run_id = ? and unit = ?", Integer.class, runId, unit);
        return n != null && n > 0;
    }

    private void checkpoint(String runId, String unit, String hash) {
        jdbc.update("insert into ingest_checkpoint (run_id, unit, content_hash, finished_at) values (?,?,?,?)", runId, unit, hash, now());
    }

    private JsonNode read(Path file) {
        try {
            return mapper.readTree(file.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("unreadable export file", e);
        }
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }
}
