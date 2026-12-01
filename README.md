# Ledgerline

A double-entry ledger in Java 21 and Postgres with an idempotent transfer API and a checker that verifies the ledger's invariants from the database and from the client's own record of what it was told.

This is Stage 1: one Postgres node, one API process, no message broker. Fault injection, the outbox relay and the published results come in later stages; see [Status](#status).

License: MIT, see [LICENSE](LICENSE).

## Quickstart

You need Docker (Docker Desktop on a Mac) and a free port 8080. No JDK is needed to run it. From a clone of this repository:

```sh
docker compose up --build -d --wait
```

The first build downloads Maven and the dependencies inside the image, which can take a few minutes; later starts take seconds. When the command returns, Postgres and the API are healthy:

```sh
curl -s -w '\n' localhost:8080/actuator/health
```

```json
{"groups":["liveness","readiness"],"status":"UP"}
```

Every `/v1` request needs the `X-Api-Key` header. Compose sets the key to `dev-only-api-key`, which is for local use only; set `LEDGERLINE_API_KEY` to change it. The API listens on 127.0.0.1 only.

Open a funding account that may go negative, and two customer accounts that may not:

```sh
curl -s -w '\n' -X PUT localhost:8080/v1/accounts/funding-usd -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -d '{"currency":"USD","allowOverdraft":true}'
curl -s -w '\n' -X PUT localhost:8080/v1/accounts/alice -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -d '{"currency":"USD","allowOverdraft":false}'
curl -s -w '\n' -X PUT localhost:8080/v1/accounts/bob -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -d '{"currency":"USD","allowOverdraft":false}'
```

```json
{"id":"funding-usd","currency":"USD","allowOverdraft":true,"balance":0,"entrySeq":0,"createdAt":"2026-12-01T10:28:03.549Z"}
{"id":"alice","currency":"USD","allowOverdraft":false,"balance":0,"entrySeq":0,"createdAt":"2026-12-01T10:28:03.566Z"}
{"id":"bob","currency":"USD","allowOverdraft":false,"balance":0,"entrySeq":0,"createdAt":"2026-12-01T10:28:03.577Z"}
```

Money enters the ledger only as a transfer from the funding account. Amounts are integers in minor units (10000 is 100.00 USD). The transfer responses list their fields in an unusual order, explained below the output:

```sh
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: mint-alice-1' -d '{"debitAccountId":"funding-usd","creditAccountId":"alice","amount":10000,"currency":"USD"}'
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-bob-1' -d '{"debitAccountId":"alice","creditAccountId":"bob","amount":2500,"currency":"USD","reference":"inv-77"}'
```

```json
{"amount": 10000, "status": "posted", "currency": "USD", "postedAt": "2026-12-01T10:28:03.590Z", "reference": null, "transferId": "01a23125-b189-70b5-ae19-88f35608c95a", "debitAccountId": "funding-usd", "idempotencyKey": "mint-alice-1", "creditAccountId": "alice"}
{"amount": 2500, "status": "posted", "currency": "USD", "postedAt": "2026-12-01T10:28:03.610Z", "reference": "inv-77", "transferId": "01a23125-b19b-7d17-858a-09d96a1d4c4c", "debitAccountId": "alice", "idempotencyKey": "pay-bob-1", "creditAccountId": "bob"}
```

The key order looks odd because the response is stored in a Postgres `jsonb` column with the idempotency key, and the API returns the stored text. That is what makes a retry byte-identical to the first answer. Send the second request again with the same key and body:

```sh
curl -s -D - -o /dev/null -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-bob-1' -d '{"debitAccountId":"alice","creditAccountId":"bob","amount":2500,"currency":"USD","reference":"inv-77"}'
```

```
HTTP/1.1 201
Idempotent-Replayed: true
```

(other headers left out). No second transfer was posted. The same key with a different body is refused, and so is a payment Alice cannot cover:

```sh
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-bob-1' -d '{"debitAccountId":"alice","creditAccountId":"bob","amount":9999,"currency":"USD","reference":"inv-77"}'
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: pay-bob-2' -d '{"debitAccountId":"alice","creditAccountId":"bob","amount":50000,"currency":"USD"}'
```

```json
{"type":"about:blank","title":"Conflict","status":409,"detail":"Idempotency-Key pay-bob-1 was used for a different request","code":"IDEMPOTENCY_KEY_REUSED","outcome":"not_applied"}
{"code": "INSUFFICIENT_FUNDS", "type": "about:blank", "title": "Unprocessable Content", "detail": "The debit account does not allow overdraft and its balance is below the amount.", "status": 422, "outcome": "not_applied"}
```

The 422 is stored under `pay-bob-2`, so retrying that key returns the same 422 even after Alice is funded. Balances after all of this:

```sh
curl -s -w '\n' localhost:8080/v1/accounts/alice -H 'X-Api-Key: dev-only-api-key'
curl -s -w '\n' localhost:8080/v1/accounts/bob -H 'X-Api-Key: dev-only-api-key'
```

```json
{"id":"alice","currency":"USD","allowOverdraft":false,"balance":7500,"entrySeq":2,"createdAt":"2026-12-01T10:28:03.566Z"}
{"id":"bob","currency":"USD","allowOverdraft":false,"balance":2500,"entrySeq":1,"createdAt":"2026-12-01T10:28:03.577Z"}
```

Your ids and timestamps will differ. Stop the stack and delete its data with:

```sh
docker compose down -v
```

## Build and test from source

Building needs JDK 21 (the build refuses other versions) and a running Docker, which the tests use to start Postgres through Testcontainers. One command runs everything:

```sh
./mvnw verify
```

If your default `java` is another version, point the build at a JDK 21 for that command:

```sh
JAVA_HOME=/path/to/jdk-21 ./mvnw verify
```

That runs the unit tests, the integration tests against `postgres:18.7`, and the acceptance tests in `ledgerline-it`, which drive the running app over HTTP and then run the checker.

## How it works

Each transfer is one READ COMMITTED transaction on Postgres:

1. Take a transaction-scoped advisory lock on the idempotency key, so requests with the same key run one at a time.
2. Look the key up. The same request hash replays the stored status and body; a different hash is a 409.
3. Lock both accounts with one `SELECT ... ORDER BY id FOR UPDATE`, so every transaction locks accounts in the same order and two opposite transfers cannot deadlock.
4. Decide before writing anything: missing account, currency mismatch or insufficient funds is a 422, stored under the key and committed like a success.
5. Insert the transfer, move both cached balances, append one debit and one credit entry that each record the account's position (`account_seq`) and balance after the entry, and store the 201 under the key.

The database backs the code up: entries, transfers and idempotency keys are append-only (triggers reject UPDATE, DELETE and TRUNCATE), a deferred constraint trigger refuses to commit a transfer without exactly one matching debit and one matching credit, a CHECK refuses a negative balance on an account that does not allow overdraft, and the app's database role may update only an account's `balance` and `entry_seq` columns. Uniqueness of a key lives in one table only, so a test-only switch that skips the key handling really does produce duplicate transfers, and the checker has something to catch.

Every error is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem with two extra fields: `code`, and on writes `outcome`, which says whether the client may assume nothing happened. The server knows whether it had sent `COMMIT`. A failure before that point is a 503 with `outcome: "not_applied"` and is safe to retry. A failure during or after `COMMIT` is a 500 with `outcome: "unknown"`. A 503 `KEY_IN_FLIGHT`, sent when another request with the same key holds the lock past its timeout, is also `unknown`. A client resolves an unknown outcome by retrying with the same key and body until it gets a definite answer.

The checker (`ledgerline-verify`) reads the ledger as a read-only role and compares it with the client's history of requests and answers. Stage 1 checks conservation (all entries sum to zero), balanced transfers with no orphans, at most one transfer per key, durability of every acknowledged transfer, resolution of every indefinite request, cached balances against the entries, and that no non-overdraft account ever went below zero at any entry. Each invariant has a test that corrupts a scratch database by hand and expects the checker to fail.

## What we claim and what we don't

We claim, for this stage, what the tests in this repository show on every `./mvnw verify`:

- One idempotency key produces at most one transfer. 100 concurrent requests with one key and body create one transfer and all get the same 201 body (`IdempotencyAcceptanceIT`). The same key with another body gets a 409.
- 10,000 transfers across 100 accounts from concurrent virtual threads leave every Stage 1 invariant intact, as judged by the checker (`TenThousandTransfersIT`).
- With the idempotency handling switched off by a test-only flag, the checker reports duplicate transfers (`SkipIdempotencyMutationIT`). The flag only works under a dedicated Spring profile, and the app refuses to start if it is set without that profile.
- Opposite transfers between the same two accounts on many threads finish without a deadlock, and concurrent debits cannot overdraw an account (`PostingConcurrencyIT`).

We do not claim:

- Anything under faults yet. Stage 1 has no fault injection; process kills, pauses and network faults arrive in Stage 3, and their results will be published with the raw run output.
- Exactly-once delivery. There is no broker in Stage 1; Stage 2 adds an outbox and an inbox for effectively-once effects, which is a weaker and more precise claim.
- Tamper resistance. The triggers stop the application and its owner role from editing history through normal SQL, but the owner role can disable a trigger, and the app role can set an account's cached balance without writing an entry. The checker's derived-balance check is what would catch the second case.
- Clock-related faults, more than one region, or more than one Postgres node.
- A performance figure. The API's connection pool size (32) was chosen from a small sweep (median of three warm runs per size, on one laptop), and the differences between the larger sizes were within run-to-run noise. Throughput and latency numbers will come from the Stage 3 benchmark, with the hardware and settings beside them.
- Production readiness. Idempotency keys never expire (so the checker can verify all of them; a real system would expire them after a retention window), authentication is a single API key, and there is no rate limiting.

## Prior work we measured the design against

- [TigerBeetle](https://docs.tigerbeetle.com/): debits and credits as immutable transfers, cached balances on the account, and the rule that retrying a [transfer id](https://docs.tigerbeetle.com/reference/transfer/) with different fields is an error rather than a silent success. Ledgerline applies the same rule to its idempotency keys.
- [Jepsen](https://jepsen.io/): the ok, fail and info classification of client operations, and the insistence that a client not turn a definite failure into an indefinite one. The [PostgreSQL 12.3 analysis](https://jepsen.io/analyses/postgresql-12.3) found anomalies under SERIALIZABLE, which is why Ledgerline relies on explicit locks and constraints at READ COMMITTED instead of on the isolation level.

## Status

| Stage | Contents | State |
|---|---|---|
| 1 | Ledger, idempotent transfer API, checker, concurrency and acceptance tests | This code |
| 2 | Transactional outbox, relay to Kafka, idempotent consumer, reconciliation, Grafana | Planned |
| 3 | Seeded fault-injection harness, mutation runs under faults, benchmark, published results | Planned |

## Repository layout

| Path | What is in it |
|---|---|
| `ledgerline-schema` | Flyway migrations: tables, triggers and grants |
| `ledgerline-app` | Spring Boot application: accounts, posting, idempotency, HTTP API |
| `ledgerline-verify` | History format, HTTP client, seeded workload and the invariant checker (plain Java) |
| `ledgerline-it` | Acceptance tests that run the app and then the checker |
| `deploy/postgres/initdb` | Database roles and per-role timeouts |
| `compose.yaml`, `Dockerfile` | The local stack |
