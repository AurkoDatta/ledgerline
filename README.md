# Ledgerline

A double-entry ledger in Java 21 and Postgres with an idempotent transfer API, a transactional outbox that publishes every posted transfer to Kafka, a consumer that applies each event once, a reconciliation engine, and a checker that verifies the invariants from the database and from the client's own record of what it was told.

This is Stage 2: one Postgres node, one Kafka broker, and one process each for the API, the outbox relay and the consumer. The fault-injection harness and the published results come in Stage 3; see [Status](#status).

License: MIT, see [LICENSE](LICENSE).

## Quickstart

You need Docker (Docker Desktop on a Mac), at least 3 GiB of memory for Docker (4 GiB with the dashboard), and a free port 8080. No JDK is needed to run it. If you ran an earlier version of this stack, remove its volumes first with `docker compose down -v`: a Stage 1 database has transfers with no outbox rows, and the checker would report those as lost events. From a clone of this repository:

```sh
docker compose up --build -d --wait
```

The first build downloads Maven and the dependencies inside the image, which can take a few minutes; later starts take seconds. When the command returns, Postgres, Kafka, the API, the relay and the consumer are healthy:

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

Every posted transfer also wrote an outbox row in the same transaction. Within about a second the relay publishes those rows to Kafka, and the consumer applies each event to the `downstream` schema, which stands in for another service's database (if the table below comes back empty, run the command again):

```sh
docker compose exec -T postgres psql -U postgres -d ledgerline -c 'SELECT account_id, net, event_count FROM downstream.account_totals ORDER BY account_id'
```

```
 account_id  |  net   | event_count
-------------+--------+-------------
 alice       |   7500 |           2
 bob         |   2500 |           1
 funding-usd | -10000 |           1
(3 rows)
```

The totals match the ledger balances, and each transfer counted once. The rejected and replayed requests produced no events.

### Reconciliation

The account `bank-nostro-USD` stands for the bank's clearing account; transfers to or from it are external payments, and the bank's settlement file lists each one. Open it and send it two payments from Alice:

```sh
curl -s -w '\n' -X PUT localhost:8080/v1/accounts/bank-nostro-USD -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -d '{"currency":"USD","allowOverdraft":true}'
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: wire-1' -d '{"debitAccountId":"alice","creditAccountId":"bank-nostro-USD","amount":1000,"currency":"USD","reference":"wire-1"}'
curl -s -w '\n' -X POST localhost:8080/v1/transfers -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: application/json' -H 'Idempotency-Key: wire-2' -d '{"debitAccountId":"alice","creditAccountId":"bank-nostro-USD","amount":500,"currency":"USD","reference":"wire-2"}'
```

Now write a settlement file in which the bank agrees with the first payment and reports 550 instead of 500 for the second, then reconcile it against today's ledger (UTC):

```sh
TODAY=$(date -u +%F)
WIRE1=$(curl -s 'localhost:8080/v1/transfers?idempotencyKey=wire-1' -H 'X-Api-Key: dev-only-api-key' | sed -E 's/.*"transferId": "([^"]+)".*/\1/')
WIRE2=$(curl -s 'localhost:8080/v1/transfers?idempotencyKey=wire-2' -H 'X-Api-Key: dev-only-api-key' | sed -E 's/.*"transferId": "([^"]+)".*/\1/')
printf 'bank_ref,value_date,direction,amount,currency,transfer_ref\nbk-1,%s,C,1000,USD,%s\nbk-2,%s,C,550,USD,%s\n' "$TODAY" "$WIRE1" "$TODAY" "$WIRE2" > settlement.csv
curl -s -w '\n' -X POST "localhost:8080/v1/reconciliations?valueDate=$TODAY" -H 'X-Api-Key: dev-only-api-key' -H 'Content-Type: text/csv' --data-binary @settlement.csv
```

```json
{"runId":"01a24597-663a-75da-8edc-c6c2609fff05","valueDate":"2026-12-05","fileSha256":"6875ff80f2dceeb599f982c11562688931c525d7cf022c63e2a4b9aa0cacc407","rowCount":2,"matched":1,"breakCount":1,"driftAmount":50,"breaks":[{"type":"AMOUNT_MISMATCH","transferRef":"01a24597-3bfe-7fb6-bbe4-eff6ebc54cf1","bankRef":"bk-2","ledgerAmount":500,"bankAmount":550,"ledgerDate":"2026-12-05","bankDate":"2026-12-05"}]}
```

One payment matched and one break was found. `driftAmount`, the sum of the absolute differences, is also exported as the `ledgerline_recon_drift` metric.

### Dashboard

Grafana and Prometheus are off by default. Start them alongside the stack with:

```sh
docker compose --profile observability up -d --wait
```

Then open <http://localhost:3000> (user `admin`, password `dev-only-grafana`, a development default) and the Ledgerline dashboard, which shows transfers per second, p99 latency of `POST /v1/transfers`, and reconciliation drift both for the latest run and over time.

![Ledgerline dashboard under load: transfers per second, p99 transfer latency, the latest reconciliation drift in USD and the drift over time](docs/grafana-dashboard.png)

Your ids and timestamps will differ. Stop the stack, including the dashboard if you started it, and delete its data with:

```sh
docker compose --profile observability down -v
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
6. Insert an outbox row with the `TransferPosted` event, still in the same transaction.

The database backs the code up: entries, transfers and idempotency keys are append-only (triggers reject UPDATE, DELETE and TRUNCATE), a deferred constraint trigger refuses to commit a transfer without exactly one matching debit and one matching credit, a CHECK refuses a negative balance on an account that does not allow overdraft, and the app's database role may update only an account's `balance` and `entry_seq` columns. Uniqueness of a key lives in one table only, so a test-only switch that skips the key handling really does produce duplicate transfers, and the checker has something to catch.

Every error is an [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) problem with two extra fields: `code`, and on writes `outcome`, which says whether the client may assume nothing happened. The server knows whether it had sent `COMMIT`. A failure before that point is a 503 with `outcome: "not_applied"` and is safe to retry. A failure during or after `COMMIT` is a 500 with `outcome: "unknown"`. A 503 `KEY_IN_FLIGHT`, sent when another request with the same key holds the lock past its timeout, is also `unknown`. A client resolves an unknown outcome by retrying with the same key and body until it gets a definite answer.

### From the ledger to the downstream service

A transfer and its event commit together or not at all, so the ledger never posts a transfer that is never announced, and never announces one that rolled back. Getting the event out of Postgres and applied exactly once on the other side takes two more pieces, each built here rather than taken from a library:

- The relay polls `ledger.outbox` for rows with `published_at IS NULL`, locked with `FOR UPDATE SKIP LOCKED`, sends them to the topic `ledger.transfer-posted.v1` with an idempotent producer (`acks=all`), and marks them published only after Kafka has acknowledged every send. It selects by the unpublished flag, never by a high-water mark on the row id: a transaction that took a lower id can commit after one with a higher id, and a high-water mark would skip its event forever. If the relay dies after sending and before marking, it sends the batch again on restart. Delivery to Kafka is therefore at-least-once.
- The consumer reads the topic and, in one Postgres transaction per batch, inserts an inbox row keyed by `(consumer, event_id)` and applies the effect (activity rows and running totals) only if that insert succeeded. It commits its Kafka offsets after the database transaction. A redelivered event finds its inbox row and changes nothing. A record that cannot be parsed goes to a dead-letter table instead of blocking its partition.

That combination is what this project calls effectively-once: each event's effect is applied exactly once downstream, even though the event itself may be delivered more than once. It relies on the inbox row and the effect sharing one local transaction. It is not exactly-once delivery, it does not use Kafka transactions, and it would not hold for an effect in a system that cannot join that transaction (an email, a call to another API).

The `downstream` schema stands in for the other service's own database. The consumer's database role has no access to the `ledger` schema, but both schemas live in one Postgres here; a real deployment would give the consumer its own database, which the inbox pattern supports without change. At production scale, change data capture with [Debezium](https://debezium.io/) or an outbox library such as [Namastack Outbox](https://github.com/namastack/namastack-outbox) would replace the hand-written relay.

### Reconciliation

Reconciliation compares the ledger with a bank's settlement file for one value date. The ledger side is every movement on `bank-nostro-USD` posted on that UTC date, plus any movement a file row names. Rows match on `transfer_ref`, the ledger's transfer id. Four kinds of break are reported: `MISSING_IN_BANK` (a ledger movement the file lacks), `MISSING_IN_LEDGER` (a file row with no ledger movement), `AMOUNT_MISMATCH` and `DATE_MISMATCH`. Every run and its breaks are stored. Out of scope: timing differences that span value dates, partial settlements, and currencies other than USD.

### The checker

The checker (`ledgerline-verify`) reads the ledger as a read-only role and compares it with the client's history of requests and answers. It checks conservation (all entries sum to zero), balanced transfers with no orphans, at most one transfer per key, durability of every acknowledged transfer, resolution of every indefinite request, cached balances against the entries, and that no non-overdraft account ever went below zero at any entry. Since Stage 2 it also checks effectively-once delivery once the system has drained: every transfer has exactly one outbox row, every row was published, every event has exactly one inbox row and exactly two activity rows, the downstream totals equal the ledger balances, and the dead-letter table is empty. Each invariant has a test that corrupts a scratch database by hand and expects the checker to fail.

## What we claim and what we don't

We claim what the tests in this repository show on every `./mvnw verify`:

- One idempotency key produces at most one transfer. 100 concurrent requests with one key and body create one transfer and all get the same 201 body (`IdempotencyAcceptanceIT`). The same key with another body gets a 409.
- 10,000 transfers across 100 accounts from concurrent virtual threads leave every Stage 1 invariant intact, as judged by the checker (`TenThousandTransfersIT`).
- With the idempotency handling switched off by a test-only flag, the checker reports duplicate transfers (`SkipIdempotencyMutationIT`). The flag only works under a dedicated Spring profile, and the app refuses to start if it is set without that profile.
- Opposite transfers between the same two accounts on many threads finish without a deadlock, and concurrent debits cannot overdraw an account (`PostingConcurrencyIT`).
- 2,000 transfers flow through the outbox, Kafka and the consumer, and once drained every invariant holds, including effectively-once (`NoFaultDeliveryIT`).
- Killing the relay, or the consumer, early, midway and late in a stream of transfers and restarting it loses no event and applies none twice (`RelayKillDeliveryIT`, `ConsumerKillDeliveryIT`).
- Replaying the whole topic into the consumer changes nothing (`ReplayControlIT`). With the inbox check switched off by a test-only flag, the same replay produces duplicate effects and the checker reports them (`SkipInboxReplayIT`).
- Given a settlement file with one planted break of each kind, reconciliation reports exactly the planted breaks and nothing else, and a clean file gives zero breaks and zero drift (`ReconciliationAcceptanceIT`).

We do not claim:

- Anything under faults beyond the relay and consumer kills above. Seeded runs with process kills and pauses of every service and network faults on every link arrive in Stage 3, and their results will be published with the raw run output.
- Exactly-once delivery. Events can reach Kafka and the consumer more than once; the claim is effectively-once effects, as described above.
- Durability of Kafka across a machine or power failure. The broker is a single node with replication factor 1.
- Tamper resistance. The triggers stop the application and its owner role from editing history through normal SQL, but the owner role can disable a trigger, and the app role can set an account's cached balance without writing an entry. The checker's derived-balance check is what would catch the second case.
- Clock-related faults, more than one region, or more than one Postgres node or Kafka broker.
- A performance figure. The API's connection pool size (32) was chosen from a small sweep (median of three warm runs per size, on one laptop), and the differences between the larger sizes were within run-to-run noise. Throughput and latency numbers will come from the Stage 3 benchmark, with the hardware and settings beside them.
- Production readiness. Idempotency keys never expire (so the checker can verify all of them; a real system would expire them after a retention window), authentication is a single API key, and there is no rate limiting.

## Memory

Measured with `docker stats` on Docker Desktop for Mac (VM limit 7.75 GiB), with the dashboard profile on, after a 10,000-transfer burst and while a test client posted about 280 transfers a second for 340 seconds: the seven services used about 2.3 GiB at rest and 3.0 GiB at the highest sample under load. Grafana and Prometheus account for about 1 GiB of that, so the five core services (Postgres, Kafka, API, relay and consumer) used about 1.5 GiB at rest and about 2.2 GiB at their peaks under load. Kafka runs with a fixed 512 MiB heap. The load figure describes the measurement, not a throughput claim.

## Prior work we measured the design against

- [TigerBeetle](https://docs.tigerbeetle.com/): debits and credits as immutable transfers, cached balances on the account, and the rule that retrying a [transfer id](https://docs.tigerbeetle.com/reference/transfer/) with different fields is an error rather than a silent success. Ledgerline applies the same rule to its idempotency keys.
- [Jepsen](https://jepsen.io/): the ok, fail and info classification of client operations, and the insistence that a client not turn a definite failure into an indefinite one. The [PostgreSQL 12.3 analysis](https://jepsen.io/analyses/postgresql-12.3) found anomalies under SERIALIZABLE, which is why Ledgerline relies on explicit locks and constraints at READ COMMITTED instead of on the isolation level.

## Status

| Stage | Contents | State |
|---|---|---|
| 1 | Ledger, idempotent transfer API, checker, concurrency and acceptance tests | Done |
| 2 | Transactional outbox, relay to Kafka, idempotent consumer, reconciliation, Grafana | Done |
| 3 | Seeded fault-injection harness, mutation runs under faults, benchmark, published results | In progress |

## Repository layout

| Path | What is in it |
|---|---|
| `ledgerline-schema` | Flyway migrations: tables, triggers and grants |
| `ledgerline-app` | Spring Boot application in three roles: the API (accounts, posting, idempotency, reconciliation), the outbox relay and the consumer |
| `ledgerline-verify` | History format, HTTP client, seeded workload and the invariant checker (plain Java) |
| `ledgerline-it` | Acceptance tests that run the app and then the checker, including the delivery tests that kill the relay and the consumer |
| `ledgerline-harness` | The Stage 3 fault-injection harness (in progress) |
| `observability` | Prometheus configuration and the provisioned Grafana dashboard |
| `deploy/postgres/initdb` | Database roles and per-role timeouts |
| `compose.yaml`, `Dockerfile` | The local stack |
