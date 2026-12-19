package com.example.memberhub.ingest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ingests the configured tenants once the app is up. Because ingest is idempotent and resumable,
 * a restart simply finishes any interrupted run and otherwise changes nothing.
 */
@Component
public class StartupIngest {
    private static final Logger log = LoggerFactory.getLogger(StartupIngest.class);

    private final IngestService ingest;
    private final List<String> tenants;
    private final AtomicReference<String> state = new AtomicReference<>("PENDING");

    public StartupIngest(IngestService ingest, @Value("${app.ingest-on-startup:}") String tenants) {
        this.ingest = ingest;
        this.tenants = Arrays.stream(tenants.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        if (tenants.isEmpty()) {
            state.set("SKIPPED");
            return;
        }
        Thread t = new Thread(() -> {
            state.set("RUNNING");
            boolean ok = true;
            for (String tenant : tenants) {
                try {
                    ingest.ingest(tenant, null);
                } catch (RuntimeException e) {
                    ok = false;
                    log.error("startup ingest failed tenant={} error={}", tenant, e.getClass().getSimpleName());
                }
            }
            state.set(ok ? "COMPLETED" : "FAILED");
        }, "startup-ingest");
        t.setDaemon(true);
        t.start();
    }

    public String state() {
        return state.get();
    }

    /** Ready once the attempt is over; a failed ingest still serves the previous golden records. */
    public boolean finished() {
        String s = state.get();
        return !s.equals("PENDING") && !s.equals("RUNNING");
    }
}
