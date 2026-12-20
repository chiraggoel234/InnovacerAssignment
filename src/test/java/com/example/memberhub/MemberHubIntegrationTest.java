package com.example.memberhub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:main;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "app.ingest-on-startup=",
        "app.api-keys=heron-point:agent:agent-k,heron-point:admin:admin-k,other-aco:admin:other-k"
})
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MemberHubIntegrationTest {
    static final String T = "/api/v1/tenants/heron-point";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper om;

    JsonNode call(org.springframework.test.web.servlet.RequestBuilder rb, int expect) throws Exception {
        String body = mvc.perform(rb).andExpect(status().is(expect)).andReturn().getResponse().getContentAsString();
        return body.isEmpty() ? null : om.readTree(body);
    }

    JsonNode ingest() throws Exception {
        return call(post(T + "/admin/ingest").header("X-API-Key", "admin-k"), 200);
    }

    JsonNode lookup(String id) throws Exception {
        return call(post(T + "/members/lookup").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"mbr_id\":\"" + id + "\"}"), 200);
    }

    Map<String, Object> snapshot() {
        Map<String, Object> s = new LinkedHashMap<>();
        for (String table : List.of("source_member", "source_claim", "golden_member", "member_xref", "merge_audit", "match_review", "ingest_reject")) {
            s.put(table, jdbc.queryForObject("select count(*) from " + table, Integer.class));
        }
        s.put("golden_values", jdbc.queryForList("select golden_id, content_hash, updated_at from golden_member order by golden_id"));
        return s;
    }

    @Test @Order(1)
    void ingestBuildsGoldenRecordsAndMergesNicknameDuplicates() throws Exception {
        JsonNode run = ingest();
        assertThat(run.get("recordsSeen").asInt()).isEqualTo(115 + 8);
        assertThat(run.get("rejectsNew").asInt()).isZero();

        assertThat(jdbc.queryForObject("select count(distinct mbr_id) from source_member", Integer.class)).isEqualTo(115);
        assertThat(jdbc.queryForObject("select count(*) from merge_audit", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from golden_member", Integer.class)).isEqualTo(112);

        // Paco -> Francisco, Bill -> William, Lola -> Dolores: the alias resolves to the formal-name record.
        assertThat(lookup("SYN-M-105520").get("golden_id").asText()).isEqualTo("SYN-M-865789");
        assertThat(lookup("SYN-M-669928").get("golden_id").asText()).isEqualTo("SYN-M-100977");
        assertThat(lookup("SYN-M-985359").get("golden_id").asText()).isEqualTo("SYN-M-790386");

        // Namesakes with different birth years are NOT merged.
        assertThat(jdbc.queryForObject("select count(*) from golden_member where first_name = 'Yolanda' and last_name = 'Villarreal'", Integer.class)).isEqualTo(3);

        // Claims close gaps.
        JsonNode m = lookup("SYN-M-814860");
        assertThat(m.get("open_gaps").toString()).doesNotContain("GSD");
        assertThat(m.get("gaps_closed_by_claims").toString()).contains("GSD");
    }

    @Test @Order(2)
    void reIngestChangesNoCountsOrValues() throws Exception {
        Map<String, Object> before = snapshot();
        JsonNode run = ingest();
        assertThat(run.get("recordsNew").asInt()).isZero();
        assertThat(run.get("recordsUnchanged").asInt()).isEqualTo(123);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test @Order(3)
    void callListExcludesRevokedDeceasedPendingAndClosedGaps() throws Exception {
        Set<String> listed = new HashSet<>();
        for (String cm : jdbc.queryForList("select distinct care_manager from golden_member", String.class)) {
            JsonNode list = call(get(T + "/call-list").param("care_manager", cm).param("size", "200")
                    .param("as_of", "2026-12-15").header("X-API-Key", "agent-k"), 200);
            List<Integer> scores = new ArrayList<>();
            list.get("items").forEach(i -> {
                listed.add(i.get("member").get("golden_id").asText());
                scores.add(i.get("priority_score").asInt());
                assertThat(i.get("member").get("outreach_consent").asText()).isNotEqualTo("revoked");
                assertThat(i.get("member").get("enrollment_status").asText()).isEqualTo("active");
            });
            assertThat(scores).isSortedAccordingTo(Comparator.reverseOrder());
        }
        List<String> mustNotAppear = jdbc.queryForList(
                "select golden_id from golden_member where outreach_consent = 'revoked' or enrollment_status <> 'active'", String.class);
        assertThat(mustNotAppear).isNotEmpty();
        assertThat(listed).doesNotContainAnyElementsOf(mustNotAppear);
        assertThat(listed).doesNotContain("SYN-M-880906");   // only gap (GSD) closed by a claim
        assertThat(listed).contains("SYN-M-200658");
    }

    @Test @Order(4)
    void outcomesAreIdempotentAndRevocationRemovesFromCallList() throws Exception {
        String body = "{\"mbr_id\":\"SYN-M-200658\",\"outcome\":\"declined\",\"contacted_at\":\"2026-12-16T15:00:00Z\",\"consent\":\"revoked\",\"idempotency_key\":\"k-1\"}";
        JsonNode first = call(post(T + "/outcomes").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON).content(body), 200);
        JsonNode again = call(post(T + "/outcomes").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON).content(body), 200);
        assertThat(first.get("duplicate").asBoolean()).isFalse();
        assertThat(again.get("duplicate").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from contact_outcome", Integer.class)).isEqualTo(1);
        assertThat(lookup("SYN-M-200658").get("outreach_consent").asText()).isEqualTo("revoked");

        JsonNode list = call(get(T + "/call-list").param("care_manager", "Chandra P.").param("size", "200")
                .header("X-API-Key", "agent-k"), 200);
        assertThat(list.get("items").toString()).doesNotContain("SYN-M-200658");

        // A later re-ingest (whose export still says "granted") must not undo the revocation.
        ingest();
        assertThat(lookup("SYN-M-200658").get("outreach_consent").asText()).isEqualTo("revoked");
    }

    @Test @Order(5)
    void authIsTenantScopedAndRoleChecked() throws Exception {
        call(post(T + "/members/lookup").contentType(MediaType.APPLICATION_JSON).content("{\"mbr_id\":\"SYN-M-200658\"}"), 401);
        call(post(T + "/members/lookup").header("X-API-Key", "other-k").contentType(MediaType.APPLICATION_JSON).content("{\"mbr_id\":\"SYN-M-200658\"}"), 403);
        call(post(T + "/admin/ingest").header("X-API-Key", "agent-k"), 403);
        mvc.perform(get("/admin/heron-point").header("Authorization", "Basic " + Base64.getEncoder().encodeToString("x:admin-k".getBytes()))).andExpect(status().isOk());
        mvc.perform(get("/admin/heron-point")).andExpect(status().isUnauthorized());
        call(get("/healthz"), 200);
        call(get("/readyz"), 200);
    }

    @Test @Order(5)
    void publicStatusNeedsNoKeyAndHasNoMemberData() throws Exception {
        String body = mvc.perform(get("/status.json")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode counts = om.readTree(body).get("tenants").get("heron-point").get("counts");
        assertThat(counts.get("golden_members").asInt()).isEqualTo(112);
        assertThat(counts.get("source_member_ids").asInt()).isEqualTo(115);
        assertThat(body).doesNotContain("SYN-M-").doesNotContain("Oyelaran").doesNotContain("555-01");
        mvc.perform(get("/")).andExpect(status().isOk());

        String html = mvc.perform(get("/status")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("<h1>member-hub: public status</h1>").contains("golden_members");
        assertThat(html).doesNotContain("SYN-M-").doesNotContain("Oyelaran").doesNotContain("555-01");

        // Unknown paths are 404, not 500.
        mvc.perform(get("/no-such-page")).andExpect(status().isNotFound());
    }

    @Test @Order(6)
    void searchFindsFormalNameFromNickname() throws Exception {
        JsonNode r = call(post(T + "/members/search").header("X-API-Key", "agent-k").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"bill\",\"birth_year\":1965}"), 200);
        assertThat(r.get("total").asInt()).isEqualTo(1);
        assertThat(r.get("items").get(0).get("golden_id").asText()).isEqualTo("SYN-M-100977");
    }

    @Test @Order(7)
    void logsCarryNoMemberData(CapturedOutput output) throws Exception {
        ingest();
        lookup("SYN-M-019402");
        assertThat(output.getAll()).doesNotContain("SYN-M-").doesNotContain("Fairweather").doesNotContain("555-01");
    }
}
