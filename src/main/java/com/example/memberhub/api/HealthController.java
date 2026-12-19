package com.example.memberhub.api;

import com.example.memberhub.ingest.StartupIngest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** Liveness: the process is up. Readiness: the database answers and the startup ingest has finished. */
@RestController
public class HealthController {
    private final JdbcTemplate jdbc;
    private final StartupIngest startup;

    public HealthController(JdbcTemplate jdbc, StartupIngest startup) {
        this.jdbc = jdbc;
        this.startup = startup;
    }

    @GetMapping({"/healthz", "/"})
    public Map<String, String> live() {
        return Map.of("status", "UP", "service", "member-hub");
    }

    @GetMapping("/readyz")
    public ResponseEntity<Map<String, Object>> ready() {
        boolean db;
        try {
            db = Integer.valueOf(1).equals(jdbc.queryForObject("select 1", Integer.class));
        } catch (RuntimeException e) {
            db = false;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("database", db ? "UP" : "DOWN");
        body.put("startup_ingest", startup.state());
        boolean ready = db && startup.finished();
        body.put("status", ready ? "READY" : "NOT_READY");
        return ResponseEntity.status(ready ? 200 : 503).body(body);
    }
}
