package com.example.memberhub;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The config switch turns the export off while the rest of the API stays up. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:smsoff;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
        "app.ingest-on-startup=",
        "app.sms-export.enabled=false",
        "app.api-keys=heron-point:agent:agent-k,heron-point:export:export-k"
})
@AutoConfigureMockMvc
class SmsExportSwitchTest {
    @Autowired MockMvc mvc;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void switchedOffExportAnswers503AndCallListStaysUp() throws Exception {
        mvc.perform(get("/api/v1/tenants/heron-point/exports/sms-reminders.csv").header("X-API-Key", "export-k"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error").value("export_disabled"));
        mvc.perform(get("/api/v1/tenants/heron-point/call-list").param("care_manager", "Gomez L.").header("X-API-Key", "agent-k"))
                .andExpect(status().isOk());
        // Refused pulls are logged too.
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                "select count(*) from export_pull where outcome = 'export_disabled'", Integer.class)).isEqualTo(1);
    }
}
