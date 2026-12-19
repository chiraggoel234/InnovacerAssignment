package com.example.memberhub.golden;

import com.example.memberhub.ingest.Hashing;

import java.time.Instant;
import java.util.List;

/** A golden member record. {@link #contentHash()} covers every field except updated_at. */
public record GoldenRow(
        String tenantId,
        String goldenId,
        String firstName,
        String lastName,
        String sex,
        Integer birthYear,
        String preferredLanguage,
        String phone,
        String careManager,
        String riskLevel,
        List<String> openGaps,
        List<String> closedGaps,
        Instant lastContactAt,
        String lastContactOutcome,
        String outreachConsent,
        String enrollmentStatus,
        List<String> sourceIds) {

    public String contentHash() {
        return Hashing.sha256(String.join("\u001f",
                tenantId, goldenId, firstName, lastName, String.valueOf(sex), String.valueOf(birthYear),
                String.valueOf(preferredLanguage), String.valueOf(phone), String.valueOf(careManager),
                String.valueOf(riskLevel), String.join(",", openGaps), String.join(",", closedGaps),
                String.valueOf(lastContactAt), String.valueOf(lastContactOutcome), outreachConsent,
                enrollmentStatus, String.join(",", sourceIds)));
    }

    public GoldenRow withContact(Instant at, String outcome) {
        return new GoldenRow(tenantId, goldenId, firstName, lastName, sex, birthYear, preferredLanguage, phone,
                careManager, riskLevel, openGaps, closedGaps, at, outcome, outreachConsent, enrollmentStatus, sourceIds);
    }

    public GoldenRow withConsent(String consent) {
        return new GoldenRow(tenantId, goldenId, firstName, lastName, sex, birthYear, preferredLanguage, phone,
                careManager, riskLevel, openGaps, closedGaps, lastContactAt, lastContactOutcome, consent,
                enrollmentStatus, sourceIds);
    }
}
