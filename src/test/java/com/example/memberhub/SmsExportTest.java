package com.example.memberhub;

import com.example.memberhub.api.SmsExportService;
import com.example.memberhub.golden.GoldenRepository;
import com.example.memberhub.golden.GoldenRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smsexport;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "app.ingest-on-startup=",
        "app.api-keys=heron-point:agent:agent-k,heron-point:admin:admin-k,heron-point:export:export-k,other-aco:export:other-export-k"
})
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SmsExportTest {
    static final String T = "/api/v1/tenants/heron-point";
    static final String CSV = T + "/exports/sms-reminders.csv";
    static final String DAY = "2026-12-15";
    static final Instant AS_OF = Instant.parse(DAY + "T00:00:00Z");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper om;
    @Autowired SmsExportService export;

    List<Map<String, String>> pull() throws Exception {
        String body = mvc.perform(get(CSV).param("as_of", AS_OF.toString()).header("X-API-Key", "export-k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String[] lines = body.split("\r\n");
        assertThat(lines[0]).isEqualTo("export_token,first_name,phone,language,measure_code");
        List<Map<String, String>> rows = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String[] c = lines[i].split(",", -1);
            assertThat(c).hasSize(5);
            rows.add(Map.of("token", c[0], "first_name", c[1], "phone", c[2], "language", c[3], "measure_code", c[4]));
        }
        return rows;
    }

    Map<String, GoldenRow> goldenByToken() {
        return jdbc.query("select * from golden_member where tenant_id = 'heron-point'", GoldenRepository.MAPPER).stream()
                .collect(Collectors.toMap(g -> export.token("heron-point", g.goldenId()), g -> g));
    }

    Set<String> callListGoldenIds() throws Exception {
        Set<String> ids = new HashSet<>();
        for (String cm : jdbc.queryForList("select distinct care_manager from golden_member where care_manager is not null", String.class)) {
            String body = mvc.perform(get(T + "/call-list").param("care_manager", cm).param("as_of", DAY).param("size", "200")
                    .header("X-API-Key", "agent-k")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            for (JsonNode item : om.readTree(body).get("items")) {
                assertThat(ids.add(item.get("member").get("golden_id").asText())).as("member on two call lists").isTrue();
            }
        }
        return ids;
    }

    @Test @Order(1)
    void rolesAreEnforced() throws Exception {
        mvc.perform(post(T + "/admin/ingest").header("X-API-Key", "admin-k")).andExpect(status().isOk());
        mvc.perform(get(CSV)).andExpect(status().isUnauthorized());
        mvc.perform(get(CSV).header("X-API-Key", "agent-k")).andExpect(status().isForbidden());
        mvc.perform(get(CSV).header("X-API-Key", "other-export-k")).andExpect(status().isForbidden());
        mvc.perform(get(CSV).header("X-API-Key", "admin-k")).andExpect(status().isOk());
        // The export key reaches nothing but the export.
        mvc.perform(get(T + "/call-list").param("care_manager", "Gomez L.").header("X-API-Key", "export-k")).andExpect(status().isForbidden());
        mvc.perform(post(T + "/members/lookup").header("X-API-Key", "export-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mbr_id\":\"SYN-M-105520\"}")).andExpect(status().isForbidden());
        mvc.perform(get(T + "/admin/status").header("X-API-Key", "export-k")).andExpect(status().isForbidden());
    }

    @Test @Order(2)
    void everyExclusionRuleHolds() throws Exception {
        List<Map<String, String>> rows = pull();
        Map<String, GoldenRow> golden = goldenByToken();
        assertThat(rows).isNotEmpty();
        Set<String> measures = Set.of("COL-E", "CBP", "GSD");
        for (Map<String, String> r : rows) {
            GoldenRow g = golden.get(r.get("token"));
            assertThat(g).as("token maps to a golden record").isNotNull();
            assertThat(g.outreachConsent()).isNotEqualTo("revoked");
            assertThat(g.enrollmentStatus()).isEqualTo("active");                 // not deceased, not pending
            assertThat(g.lastContactOutcome()).isNotEqualTo("wrong_number");
            if ("reached".equals(g.lastContactOutcome())) {
                assertThat(Duration.between(g.lastContactAt(), AS_OF).toDays()).isGreaterThanOrEqualTo(14);
            }
            List<String> expected = List.of("COL-E", "CBP", "GSD").stream().filter(g.openGaps()::contains).toList();
            assertThat(r.get("measure_code")).isEqualTo(String.join("|", expected)).isNotEmpty();
            assertThat(Arrays.stream(r.get("measure_code").split("\\|"))).allMatch(measures::contains);
            assertThat(r.get("first_name")).isEqualTo(g.firstName());
            assertThat(r.get("language")).as("language as recorded, never defaulted")
                    .isEqualTo(g.preferredLanguage() == null ? "" : g.preferredLanguage());
            assertThat(r.get("phone")).isEqualTo("+1" + g.phone()).matches("\\+1\\d{10}");
        }
        // Unknown consent stays in; Spanish speakers are flagged by language.
        assertThat(rows.stream().map(r -> golden.get(r.get("token")).outreachConsent())).contains("unknown");
        assertThat(rows.stream().map(r -> r.get("language"))).contains("es");
        // Every golden record is either exported or counted under exactly one exclusion reason.
        SmsExportService.Snapshot s = export.snapshot("heron-point", AS_OF);
        assertThat(s.rows().size() + s.excluded().values().stream().mapToInt(Integer::intValue).sum()).isEqualTo(112);
        assertThat(s.excluded()).containsKeys("consent_revoked", "deceased", "phone_unverified_wrong_number");
    }

    @Test @Order(3)
    void matchesTheCallListOneRowPerPerson() throws Exception {
        List<Map<String, String>> rows = pull();
        Map<String, GoldenRow> golden = goldenByToken();
        Set<String> exported = new HashSet<>();
        for (Map<String, String> r : rows) {
            assertThat(exported.add(golden.get(r.get("token")).goldenId())).as("person exported twice").isTrue();
        }
        // Same eligibility as the call list; the export only holds back unverified (wrong_number) phones.
        Set<String> expected = callListGoldenIds().stream()
                .filter(id -> golden.values().stream().noneMatch(g -> g.goldenId().equals(id) && "wrong_number".equals(g.lastContactOutcome())))
                .collect(Collectors.toSet());
        assertThat(exported).isEqualTo(expected);
        // Merged people (Paco/Francisco etc.) appear once, under the survivor.
        assertThat(exported).doesNotContain("SYN-M-105520", "SYN-M-669928", "SYN-M-985359");
    }

    @Test @Order(4)
    void noIdentifiersBeyondTheApprovedFields() throws Exception {
        String body = mvc.perform(get(CSV).param("as_of", AS_OF.toString()).header("X-API-Key", "export-k"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("SYN-M-");
        for (String last : jdbc.queryForList("select distinct last_name from golden_member", String.class)) {
            assertThat(body).doesNotContain("," + last + ",");
        }
    }

    @Test @Order(5)
    void tokenIsStableAcrossPullsAndReIngestAndResolvesForAdminOnly() throws Exception {
        List<Map<String, String>> first = pull();
        mvc.perform(post(T + "/admin/ingest").header("X-API-Key", "admin-k")).andExpect(status().isOk());
        assertThat(pull()).isEqualTo(first);

        String token = first.get(0).get("token");
        String req = "{\"export_token\":\"" + token + "\"}";
        String body = mvc.perform(post(T + "/admin/export-tokens/resolve").header("X-API-Key", "admin-k")
                .contentType(MediaType.APPLICATION_JSON).content(req)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(om.readTree(body).get("golden_id").asText()).isEqualTo(goldenByToken().get(token).goldenId());
        mvc.perform(post(T + "/admin/export-tokens/resolve").header("X-API-Key", "export-k")
                .contentType(MediaType.APPLICATION_JSON).content(req)).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select count(*) from export_pull", Integer.class)).isGreaterThanOrEqualTo(3);
    }

    @Test @Order(6)
    void revocationDropsTheMemberFromTheNextPull() throws Exception {
        List<Map<String, String>> before = pull();
        GoldenRow g = goldenByToken().get(before.get(0).get("token"));
        mvc.perform(post(T + "/outcomes").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mbr_id\":\"" + g.goldenId() + "\",\"outcome\":\"declined\",\"contacted_at\":\"2026-12-10T15:00:00Z\","
                        + "\"consent\":\"revoked\",\"idempotency_key\":\"sms-test-1\"}")).andExpect(status().isOk());
        List<Map<String, String>> after = pull();
        assertThat(after).hasSize(before.size() - 1);
        assertThat(after.stream().map(r -> r.get("token"))).doesNotContain(before.get(0).get("token"));
    }

    @Test @Order(7)
    void languageWithoutATemplateKeepsItsRealCode() throws Exception {
        // The vi member is held back today only by a wrong_number outcome; a later no_answer clears that.
        String id = jdbc.queryForObject("select golden_id from golden_member where preferred_language = 'vi'", String.class);
        String token = export.token("heron-point", id);
        assertThat(pull().stream().map(r -> r.get("token"))).doesNotContain(token);
        mvc.perform(post(T + "/outcomes").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mbr_id\":\"" + id + "\",\"outcome\":\"no_answer\",\"contacted_at\":\"2026-12-14T10:00:00Z\","
                        + "\"idempotency_key\":\"sms-test-vi\"}")).andExpect(status().isOk());
        Map<String, String> row = pull().stream().filter(r -> r.get("token").equals(token)).findFirst().orElseThrow();
        assertThat(row.get("language")).isEqualTo("vi");   // not relabelled en, not dropped
    }

    @Test @Order(8)
    void sameSnapshotGivesTheSameFileWithCountChecksumAndGeneratedAt() throws Exception {
        var a = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andExpect(status().isOk()).andReturn().getResponse();
        var b = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(b.getContentAsString()).isEqualTo(a.getContentAsString());
        assertThat(b.getHeader("X-Export-SHA256")).isEqualTo(a.getHeader("X-Export-SHA256"))
                .isEqualTo(SmsExportService.sha256(a.getContentAsString()));
        assertThat(a.getHeader("ETag")).isEqualTo("\"" + a.getHeader("X-Export-SHA256") + "\"");
        assertThat(a.getHeader("X-Export-Snapshot-Date")).isEqualTo(DAY);
        assertThat(Integer.parseInt(a.getHeader("X-Export-Row-Count")))
                .isEqualTo(a.getContentAsString().split("\r\n").length - 1);
        assertThat(Instant.parse(a.getHeader("X-Export-Generated-At"))).isNotNull();
        assertThat(a.getContentAsString()).doesNotContain("generated");   // the stamp lives in headers, not the bytes

        // A change between pulls of the same snapshot shows up as a different checksum.
        String tok = a.getContentAsString().split("\r\n")[1].split(",")[0];
        String id = goldenByToken().get(tok).goldenId();
        mvc.perform(post(T + "/outcomes").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mbr_id\":\"" + id + "\",\"outcome\":\"declined\",\"contacted_at\":\"2026-12-10T15:00:00Z\","
                        + "\"consent\":\"revoked\",\"idempotency_key\":\"sms-test-sha\"}")).andExpect(status().isOk());
        var c = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andReturn().getResponse();
        assertThat(c.getHeader("X-Export-SHA256")).isNotEqualTo(a.getHeader("X-Export-SHA256"));
        assertThat(c.getHeader("X-Export-Snapshot-Date")).isEqualTo(DAY);
        assertThat(c.getContentAsString()).doesNotContain(tok);
    }

    @Test @Order(9)
    void mergedAwayTokenResolvesToTheSurvivorOnOurSideOnly() throws Exception {
        // Simulate a token Orchard received before Paco (SYN-M-105520) was merged into Francisco (SYN-M-865789).
        String old = export.token("heron-point", "SYN-M-105520");
        jdbc.update("insert into export_token (tenant_id, token, golden_id, first_issued_at) values ('heron-point', ?, 'SYN-M-105520', current_timestamp)", old);
        JsonNode r = om.readTree(mvc.perform(post(T + "/admin/export-tokens/resolve").header("X-API-Key", "admin-k")
                .contentType(MediaType.APPLICATION_JSON).content("{\"export_token\":\"" + old + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(r.get("golden_id").asText()).isEqualTo("SYN-M-865789");
        assertThat(r.get("issued_for").asText()).isEqualTo("SYN-M-105520");
        assertThat(r.get("remapped_by_merge").asBoolean()).isTrue();

        // The survivor keeps its own token, and every token sent out is remembered.
        String survivor = export.token("heron-point", "SYN-M-865789");
        JsonNode s = om.readTree(mvc.perform(post(T + "/admin/export-tokens/resolve").header("X-API-Key", "admin-k")
                .contentType(MediaType.APPLICATION_JSON).content("{\"export_token\":\"" + survivor + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(s.get("remapped_by_merge").asBoolean()).isFalse();
        Integer exported = jdbc.queryForObject("select count(distinct token) from export_token where golden_id <> 'SYN-M-105520'", Integer.class);
        assertThat(exported).isGreaterThan(0);
        assertThat(pull()).allSatisfy(row -> assertThat(jdbc.queryForObject(
                "select count(*) from export_token where token = ?", Integer.class, row.get("token"))).isEqualTo(1));
    }

    @Test @Order(10)
    void everyPullIsLoggedWithTheChecksumServed() throws Exception {
        int before = jdbc.queryForObject("select count(*) from export_pull", Integer.class);
        var a = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andReturn().getResponse();
        var b = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andReturn().getResponse();
        List<Map<String, Object>> log = jdbc.queryForList(
                "select sha256, rows_out, outcome, role from export_pull order by id desc limit 2");
        assertThat(jdbc.queryForObject("select count(*) from export_pull", Integer.class)).isEqualTo(before + 2);
        for (Map<String, Object> row : log) {
            assertThat(row.get("sha256")).isEqualTo(a.getHeader("X-Export-SHA256"));
            assertThat(row.get("rows_out")).isEqualTo(Integer.parseInt(a.getHeader("X-Export-Row-Count")));
            assertThat(row.get("outcome")).isEqualTo("served");
            assertThat(row.get("role")).isEqualTo("export");
        }
        assertThat(b.getHeader("X-Export-SHA256")).isEqualTo(a.getHeader("X-Export-SHA256"));   // same data, same bytes
    }

    @Test @Order(11)
    void snapshotDayIsUsCentralAndGeneratedAtIsUtc() throws Exception {
        var r = mvc.perform(get(CSV).param("as_of", DAY).header("X-API-Key", "export-k")).andReturn().getResponse();
        assertThat(r.getHeader("X-Export-Snapshot-Date")).isEqualTo(DAY);
        assertThat(r.getHeader("X-Export-As-Of")).isEqualTo(DAY + "T06:00:00Z");       // 00:00 CST
        assertThat(r.getHeader("X-Export-Generated-At")).endsWith("Z");
        // 21:00 Central on the 15th is already the 16th in UTC, but it is still the 15th's snapshot.
        var late = mvc.perform(get(CSV).param("as_of", "2026-12-16T03:00:00Z").header("X-API-Key", "export-k")).andReturn().getResponse();
        assertThat(late.getHeader("X-Export-Snapshot-Date")).isEqualTo(DAY);
    }
}
