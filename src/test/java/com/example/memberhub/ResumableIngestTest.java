package com.example.memberhub;

import com.example.memberhub.ingest.IngestService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:resume;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "app.ingest-on-startup="
})
class ResumableIngestTest {
    @Autowired IngestService ingest;
    @Autowired JdbcTemplate jdbc;

    @Test
    void runStoppedPartwayIsResumedWithoutDuplicates() {
        // Crash after two of five units (page 1, page 2 done; page 3, claims, golden build pending).
        assertThatThrownBy(() -> ingest.ingest("heron-point", 2)).isInstanceOf(IngestService.SimulatedCrash.class);
        assertThat(jdbc.queryForObject("select status from ingest_run", String.class)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("select count(*) from source_member", Integer.class)).isEqualTo(100);
        assertThat(jdbc.queryForObject("select count(*) from golden_member", Integer.class)).isZero();

        IngestService.RunSummary resumed = ingest.ingest("heron-point", null);
        assertThat(resumed.resumed()).isTrue();
        assertThat(resumed.unitsSkipped()).isEqualTo(2);
        assertThat(resumed.unitsProcessedThisCall()).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from ingest_run", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from source_member", Integer.class)).isEqualTo(115);
        assertThat(jdbc.queryForObject("select count(*) from golden_member", Integer.class)).isEqualTo(112);
    }
}
