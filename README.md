# member-hub

A backend that merges vendor member exports into one golden record per person, scoped per tenant (ACO). It serves member lookup, member search and a consent-aware, prioritised call list for each care manager. All data is synthetic.

Stack: Java 17+, Spring Boot 3.4, JDBC, Flyway. Locally it uses H2 in PostgreSQL mode, and PostgreSQL when `DATABASE_URL` is set.

## How to review

Deployed at **https://member-hub-g7n3.onrender.com** (Render free plan; the first request after 15 idle minutes takes ~50 s).

**No key needed:**

| URL | Shows |
|---|---|
| [`/status`](https://member-hub-g7n3.onrender.com/status) | **Public admin/status view** (HTML): counts (115 source IDs, 112 golden, 3 merged, rejects, claims), ingest run history, rejects by reason, ingest lag. Aggregates only, no member data. Same data as JSON at [`/status.json`](https://member-hub-g7n3.onrender.com/status.json). |
| [`/readyz`](https://member-hub-g7n3.onrender.com/readyz) | Database up and startup ingest completed |
| [`/healthz`](https://member-hub-g7n3.onrender.com/healthz) | Liveness |

**With a key.** Member data is PHI, so the member endpoints require an API key. All data in this service is synthetic, so a **sample agent key** is published here for review:

```
X-API-Key: jdxp786qaebswfhg5cztoni1r2lyu043
```

It is for review only and will be rotated afterwards. It can read members, the call list and search, and log outcomes. It cannot run ingest or open the admin view. The **admin** key is provided only in the submission, never in this public repo. A real deployment would never publish a key.

```bash
URL=https://member-hub-g7n3.onrender.com
KEY=jdxp786qaebswfhg5cztoni1r2lyu043

# Prioritised, consent-aware call list for one care manager
curl -s "$URL/api/v1/tenants/heron-point/call-list?care_manager=Gomez%20L.&size=5" -H "X-API-Key: $KEY"

# Lookup by a merged-away ID (Paco) returns the golden record (Francisco, SYN-M-865789)
curl -s -X POST "$URL/api/v1/tenants/heron-point/members/lookup" -H "X-API-Key: $KEY" \
     -H "Content-Type: application/json" -d '{"mbr_id":"SYN-M-105520"}'

# Search: a nickname finds the formal name
curl -s -X POST "$URL/api/v1/tenants/heron-point/members/search" -H "X-API-Key: $KEY" \
     -H "Content-Type: application/json" -d '{"name":"bill","birth_year":1965}'
```

Admin view (merges with field conflicts, review queue, rejects): open `$URL/admin/heron-point` in a browser. Use any username and the **admin** key as the password.

To check idempotency yourself, re-run the ingest with the admin key, then compare [`/status`](https://member-hub-g7n3.onrender.com/status). The new run shows `records_new: 0` and every count stays the same:

```bash
curl -s -X POST "$URL/api/v1/tenants/heron-point/admin/ingest" -H "X-API-Key: <admin key>"
```

## Change: daily SMS reminder export for Orchard

`GET https://member-hub-g7n3.onrender.com/api/v1/tenants/heron-point/exports/sms-reminders.csv`
(header `X-API-Key: <export key>`, optional `?as_of=2026-12-15T00:00:00Z`)

Full daily CSV snapshot, one row per person:
`export_token,first_name,phone,language,measure_code` (e.g. `smx_…,Ana,+15855550176,es,CBP|GSD`).

- **Eligibility is the call list's own rule** (`CallListService.exclusion`, shared code): no revoked consent,
  no deceased or pending enrollment, at least one open COL-E/CBP/GSD gap, not reached in the last 14 days.
  Unknown consent stays in. Being on a call list does not block a text.
- **Held back on top: last outcome `wrong_number`** (decision, see note) and members with no valid phone.
- `export_token` is an HMAC of tenant + golden ID (secret from `EXPORT_TOKEN_SECRET`, else generated once and kept in `app_secret`): opaque, stable day to day,
  never the mbr_id. Admin-only `POST /admin/export-tokens/resolve` maps it back for opt-outs and delivery results.
- Each response carries `X-Export-Snapshot-Date`, `X-Export-Row-Count`, `X-Export-SHA256` (= `ETag`) and
  `X-Export-Generated-At`. The snapshot day is US Central (default today; `as_of=YYYY-MM-DD`), generated-at is UTC. Every pull is
  recomputed and logged in `export_pull` with its checksum; same data gives identical bytes, so a different
  SHA-256 for the same date means the data changed.
- Every token sent is kept in `export_token`; after a merge an old token resolves to the survivor (admin only).
- New `export` role: an export key can pull `/exports/**` and nothing else. Every pull is recorded in
  `export_pull` with counts only.
- Off switch: `SMS_EXPORT_ENABLED=false` returns 503 `export_disabled`; the API and call list stay up.
- Tests: `SmsExportTest` (each exclusion rule, exact match with the call lists, no duplicates, no IDs or last
  names, stable token, revocation) and `SmsExportSwitchTest`.

**Change note.** Daily CSV recomputed per pull from golden records, using the call list's eligibility check: no revoked, deceased or pending members, no closed gaps, nobody reached in 14 days. One row per person: stable opaque token, first name, phone, language, open measures; wrong-number contacts excluded. US Central snapshot date; headers carry row count, SHA-256, UTC generated-at. Same data, same bytes; every pull logged. Orchard retries on mismatch, else skips the day.
Assumptions (pending Ingrid/Orchard): UTF-8, CRLF, header row, E.164 phones, `|`-joined measures; zh/vi get English; merges keep the survivor's token, old tokens map back here; revocations apply next pull. Synthetic sample file sent for validation (`samples/orchard/`).
Deferred: automatic STOP handling. Rollback: `SMS_EXPORT_ENABLED=false`.

Assumptions (pending Ingrid): zh/vi members get English, language never rewritten; merges keep the survivor's token, old tokens map back on our side; revocations wait for the next daily pull, no urgent suppression list.

Deferred: automatic STOP handling.

Rollback: `SMS_EXPORT_ENABLED=false` (503; API and call list unaffected).

## Run

```bash
./mvnw test        # or: mvn test   (9 integration tests)
mvn -DskipTests package && java -jar target/member-hub.jar
# or
docker build -t member-hub . && docker run -p 8080:8080 member-hub
```

On startup the service ingests `data/heron-point/`. Local API keys are `dev-agent-key` and `dev-admin-key`. In deployment, set `API_KEYS=tenant:role:key,...`. The service refuses to start with the dev keys when `DATABASE_URL` is set.

**Deploy (Render):** New > Blueprint > this repo. `render.yaml` creates the Docker web service and a PostgreSQL database. Set `API_KEYS` when prompted. A k8s manifest is in `k8s/`.

### Endpoints

Pass the key as `X-API-Key`, as `Authorization: Bearer`, or (for the admin page) as the HTTP Basic password. Member identifiers and names always travel in request bodies, never in URLs.

| Method | Path | Role |
|---|---|---|
| GET | `/healthz`, `/readyz`, `/status` (HTML), `/status.json` (aggregates only) | public |
| POST | `/api/v1/tenants/{t}/members/lookup` `{"mbr_id":"SYN-M-105520"}` | agent |
| POST | `/api/v1/tenants/{t}/members/search` `{"name":"bill","birth_year":1965}` | agent |
| GET | `/api/v1/tenants/{t}/call-list?care_manager=Gomez%20L.&page=0&size=25[&as_of=2026-12-15]` | agent |
| POST | `/api/v1/tenants/{t}/outcomes` `{"mbr_id","outcome","contacted_at","consent?","idempotency_key"}` | agent |
| POST | `/api/v1/tenants/{t}/admin/ingest[?fail_after_units=N]` | admin |
| GET | `/api/v1/tenants/{t}/admin/status` (JSON: runs, counts, rejects, merges, reviews, metrics) | admin |
| GET | `/admin/{t}` (HTML admin view) | admin |

```bash
curl -s localhost:8080/api/v1/tenants/heron-point/call-list?care_manager=Gomez%20L. -H "X-API-Key: dev-agent-key"
curl -s -u admin:dev-admin-key localhost:8080/admin/heron-point
```

## How it works

**Ingest is idempotent and resumable.** A run has five units: three member pages (found by following `next_page`, the same way an API client would), the claims file, and the golden build. Each unit is staged and checkpointed in one transaction. A run that stops partway stays `FAILED` or `RUNNING`, and the next call resumes it, skipping units that are already checkpointed. A staged row is skipped when an identical row (by content hash) is already stored. The golden build is a deterministic function of the staged rows plus logged outcomes, and it writes only rows whose content hash changed. Re-ingesting the same files therefore changes no counts and no values, and `updated_at` is left as it was. Both properties are covered by tests (`reIngestChangesNoCountsOrValues`, `ResumableIngestTest`).

**Matching.** Records are only compared within a block that shares a normalised last name and birth year.
- *Auto-merge* when, in addition, the formal first name matches (after a small, explicit nickname map) and the phone number matches.
- *Review queue, no merge* when only the name matches, or only the phone matches.
- The survivor is the record that carries the formal first name. Every source ID still resolves through `member_xref`, and each merge is written to `merge_audit` together with its field conflicts.

**Survivorship.**
- Last contact: the latest event timestamp, not the order records arrived in.
- Consent: `revoked` from any source or outcome always wins and is never undone by a later ingest. Otherwise `granted` beats `unknown`.
- Enrollment: `deceased` beats `active`, which beats `pending`.
- Risk: the highest value wins.
- Gaps: the union of open gaps, minus gaps closed by `closes_gap` claims.
- Care manager: taken from the most recently contacted record.

**Call list.** A member is never listed if any of these apply: consent revoked, deceased, pending enrollment, no open quality gap, or reached in the last 14 days. The score is:
- risk: 40, 30, 20 or 10;
- plus 10 per open gap;
- plus staleness, up to 15 (never contacted = 15);
- minus 15 if the last outcome was `wrong_number`.

Each item comes with its reasons and flags (`ask_for_consent`, `verify_phone`, `language_es`). The response also counts how many members were excluded and why.

## Assumptions

- `unknown` consent means "not yet asked" (per `metadata.json`). These members are callable, but flagged `ask_for_consent`. Only `revoked` blocks a call.
- `pending` enrollment is not yet a member to work, so it is excluded.
- A `closes_gap` claim closes the gap whatever its service date. Claims marked `informational` (FLU, A1C-LAB, AWV) don't change gaps.
- Care manager names are staff data, not PHI, so they may appear in a query string.
- Re-granting consent after a revocation must go through a source correction. An outcome can only move consent from `unknown` to `granted`.

## Data issues found and how they were handled

| Issue | Handling |
|---|---|
| 3 nickname duplicates with different IDs, all with the same last name, birth year and phone: Paco/Francisco Oyelaran, Bill/William Lindgren, Lola/Dolores Villarreal | Auto-merged; the formal name survives; source IDs stay resolvable; written to the audit table. 115 source IDs become 112 golden records. |
| Two of those pairs disagree on care manager (Alvarez R. vs Dube N., Brooks T. vs Dube N.) | Taken from the most recently contacted record (tie: the survivor), and the conflict is recorded in `merge_audit`. **Needs confirmation with the vendor.** |
| Five full names repeat across different people (e.g. three "Yolanda Villarreal", two "Hiroshi Yarbrough") | Different birth years, so never compared and never merged. |
| 32 phone numbers are shared by more than one record (one by 4 people) | Phone is never a match key on its own. |
| `sex` often doesn't fit the first name | Not used for matching; passed through unchanged. |
| 19 records have consent `revoked`, 25 `unknown` | Revoked members are excluded everywhere in the call list, and the revocation is sticky. |
| 3 deceased members (one with an earlier `reached` contact) and 2 pending | Excluded from the call list. |
| 20 members whose last outcome was `wrong_number` | Kept, but scored lower and flagged `verify_phone`. |
| Snapshot dates disagree: the files say 2026-12-09, the brief says 2026-12-15; claims were received 12-11 to 12-15 | The latest snapshot wins per member. Four claims close gaps (one member is left with no open gap). |
| Non-ASCII names (Engström K.) | UTF-8 throughout; accents are stripped only for matching keys. |
| No malformed records in this drop | The validators and the dead-letter table (`ingest_reject`, deduplicated by hash) are in place; `/admin` shows rejects by file, index and reason, never the payload. |

## What I cut

- A real queue. Ingest runs in-process, with one lock per tenant. A second replica could start a concurrent run; in production, give the startup ingest to a single job.
- Daily export and bulk endpoints.
- A workflow to resolve review-queue items, and a UI for it. The table exists; this data produced no items.
- Encryption at the field level and an audit log of who read which member (reads are not audited, only merges). TLS and encryption at rest come from the host.
- Fetching from the vendor API itself (bearer token, rate limit 5 req/s, `Retry-After`). The service reads the same page shape from files.
- Real PostgreSQL in the test suite. Tests run on H2 in PostgreSQL mode.

## Architecture note: scaling to 5M records per tenant

The fetcher pulls vendor pages at the vendor rate limit (5 req/s, honouring `Retry-After`). It writes each page as one message to a durable queue (SQS/Kafka), partitioned by tenant. Its offset per page is the checkpoint, the same idea as `ingest_checkpoint` today.

Stage workers consume the queue. Each worker `COPY`s a page into `source_member` with `ON CONFLICT DO NOTHING` on (tenant, mbr_id, hash), then emits the blocking keys (last name + birth year) the page touched. **Backpressure:** workers take messages only up to a fixed number in flight, and the fetcher pauses when queue depth or consumer lag passes a threshold. Bad records go to a dead-letter topic and `ingest_reject`.

The golden build becomes incremental. It re-matches only the blocks that changed, and each block fits in memory: even at 5M records, a block of last name + birth year holds tens of rows. Blocks are spread across workers by hash, so two workers never merge the same person at once. The call list reads a `priority_score` column that is kept current when a record changes, behind an index on (tenant, care_manager, score). Today the score is computed per request.

Tables are partitioned by tenant (list partitioning, or one schema per tenant for large ACOs). Read traffic goes to replicas.

**What PostgreSQL gives up.** Matching that needs cross-block fuzzy search (e.g. typos in last names) wants a search index (OpenSearch) or trigram indexes, at extra cost. One primary caps write throughput, so very large tenants would need sharding by tenant. And at this scale the full rebuild that makes today's ingest trivially idempotent is too slow. Idempotency then rests on per-row hashes and deterministic block rebuilds instead.
