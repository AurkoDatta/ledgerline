# Ledgerline

A double-entry ledger in Java 21 and Postgres with an idempotent transfer API, a transactional outbox that publishes every posted transfer to Kafka, a consumer that applies each event once, a reconciliation engine, and a checker that verifies the invariants from the database and from the client's own record of what it was told.

It runs as one Postgres node, one Kafka broker, and one process each for the API, the outbox relay and the consumer. While a seeded workload runs, a fault-injection harness kills and pauses Postgres, the API, the relay and the consumer, and slows, resets or cuts the network links between all of them, Kafka's included, then checks every invariant; the [results](#results) of those runs are committed in this repository.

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

![Ledgerline dashboard during a load run: transfers per second, p99 transfer latency, and reconciliation drift for the latest run and over time. Drift reads $4,800.00 in red because the run's settlement file had a deliberately planted break.](docs/grafana-dashboard.png)

The red $4,800.00 is intended. This run reconciled against a settlement file with a deliberately planted break, to show the tile catching it. A file that matches the ledger reads $0.00 in green.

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

## Fault injection

The harness (`ledgerline-harness`) starts the whole system in Docker for each run and attacks it while a seeded workload posts transfers. It needs Docker and JDK 21. One command builds the app image and runs the campaign:

```sh
scripts/harness.sh --runs 5 --seed 42 --duration 120s
```

It prints a line as each run ends and, at the end, a results table: each run's seed, outcome, transfers, violations and any inconclusive reason, then the run, transfer and violation totals and the mutation rows in the same words as the table under [Results](#results). Mutation runs count only in the mutation rows.

`--mutation skip-idempotency`, `skip-inbox` or `commit-offset-first` starts the app with one test-only defect switched on, and the checker then has to report it. `--replay results/runs/<id>` reruns a recorded run with the same seeded workload and the same fault schedule, read from its `run.json`. Container timing differs from one run to the next, so a replay's history differs operation by operation from the original, and its outcome can differ too.

Each run starts a fresh topology on one Docker network: Postgres, a single Kafka broker, the API, the relay and the consumer, with a [Toxiproxy](https://github.com/Shopify/toxiproxy) proxy on every network link (client to API, each role to Postgres, relay and consumer to Kafka). The checker and the harness's Kafka admin client reach the system through proxies of their own that never get faults. A run:

1. creates 100 accounts and funds them;
2. posts transfers for a 10 s warm-up, then through the fault window while the nemesis applies the fault schedule;
3. heals: ends every fault, removes every network fault, starts anything killed, unpauses anything paused, and waits at least 5 s;
4. drains: waits until the client has nothing in flight, the outbox has nothing unpublished and the consumer has no lag, all at the same moment;
5. checks every invariant against the database and against the client's history.

The faults are kills (SIGKILL, then a restart after 2 to 10 s) and pauses (2 to 20 s) of Postgres, the API, the relay or the consumer; latency with jitter, a timeout, connection resets or a dropped link on any proxied link, in one direction or both; and bursts that re-send already published events to the topic, twice in a row or out of order. The schedule plans at most one process fault and one link fault at a time. A killed process is only counted as back once it answers again, and a restart that takes longer than planned can still be under way when the next process fault starts. The workload and the schedule both come from the run's seed, so every run is replayable from its seed.

A run ends PASS (every invariant holds), FAIL (an invariant is violated) or INCONCLUSIVE with a reason:

| Reason | Code | When |
|---|---|---|
| setup failed | `setup` | the topology or the account setup failed |
| fault not applied | `nemesis` | a fault failed to apply or to heal |
| drain timeout | `drain-timeout` | the backlog stopped shrinking for 60 s, or 10 minutes passed |
| history truncated | `history-truncated` | the client's history lost its tail |
| harness error | `harness-error` | the harness itself failed after setup |

A violation makes the run a FAIL even when it is also inconclusive. Inconclusive runs are counted on their own, never as passes.

Each run writes `results/runs/<utc-time>-<seed>/`: `run.json` (seed, derived seeds, settings, image digests, the harness commit and the fault schedule, written before the workload starts), `faults.jsonl` (each fault as it was applied and ended, with any error), `check.json` (the checker's report), `summary.json` (the outcome and the counts) and `history.jsonl.gz` (every request and answer). The repository keeps the first four for every run. It keeps the history only for a run without a mutation that ended FAIL or INCONCLUSIVE, because its write-up depends on it; the other histories, several megabytes each, are not committed. `scripts/results.sh` rebuilds the table under [Results](#results) and the data for the results page from every file under `results/`, so runs of your own made in the same checkout are counted too.

### Benchmark

`scripts/bench.sh` runs the compose stack with the relay and the consumer on and the dashboards off, and drives the API with [k6](https://k6.io/) in a pinned container: constant arrival rates in steps of 5 minutes, a new idempotency key for every request and no retries. Each step first runs for 15 s at its own rate as a warm-up, reported separately and not judged. A step counts as sustained when its 5 minutes ran in full with under 0.1% failed requests and no dropped iterations, and the figure reported is the highest sustained step with its client-side p99.

The recorded run (`results/bench/20261213T125351Z/`) ran on an Apple M4 Pro with 24 GB, with k6 and the whole stack in Docker Desktop on the same machine (the VM set to 14 CPUs and 8 GiB, of which Docker reports about 7.75 GiB usable), the API's pool at 32 connections and k6 2.4.0:

| Rate (per second) | p99 | Failed | Dropped iterations | Warm-up p99 | Warm-up failed | Warm-up dropped |
|---|---|---|---|---|---|---|
| 1,000 | 6.7 ms | 0% | 0 | 12 ms | 0% | 0 |
| 1,500 | 31 ms | 0% | 0 | 31 ms | 0% | 0 |
| 2,000 | 134 ms | 0% | 17 | 14 ms | 0% | 0 |
| 2,500 | 284 ms | 0% | 437 | 169 ms | 0% | 0 |
| 3,000 | 366 ms | 0% | 676 | 34 ms | 0% | 0 |
| 4,000 | 1,012 ms | 0.027% | 16,254 | 268 ms | 0% | 0 |

Under that rule the recorded run sustained 1,500 per second at a p99 of 31 ms. At 2,000 per second every request succeeded, but k6 dropped 17 of 600,000 iterations, so that step does not count.

## Results

<!-- results:begin -->
| Measure | Result |
|---|---|
| Runs (PASS / FAIL / INCONCLUSIVE) | [48 / 0 / 2](results/runs); inconclusive: fault not applied, seeds 1030, 1037 |
| Transfers across PASS runs | [6,996,733](results/runs) |
| Faults applied | [KILL 287, PAUSE 255, LATENCY 139, TIMEOUT 125, RESET_PEER 137, DOWN 137, DUPLICATE_BURST 286, REORDER_BURST 302](results/runs) |
| Client operations ok / fail / indefinite | [7,342,397 / 130,225 / 47,574](results/runs) |
| Keys still indefinite after retries: total, applied, not applied | [8,831, 866, 7,965](results/runs) |
| Invariant violations | [0](results/runs) |
| Mutation runs | [violations detected in 38 of 38 runs that reached a verdict](results/runs); 2 inconclusive (drain timeout), seeds 6108, 6112 |
| Mutation runs, commit-offset-first | [violations detected in 9 of 10 runs that reached a verdict](results/runs) |
| Sustained transfers per second and client-side p99 | [1,500 per second, p99 31 ms](results/bench/20261213T125351Z/settings.json) on Apple M4 Pro, 24 GB; Docker VM 14 CPUs, 8 GiB; API pool 32 |

<details>
<summary>Raw output of each run</summary>

- [20261211T053544Z-6100](results/runs/20261211T053544Z-6100/summary.json): FAIL, mutation skip-idempotency, detected
- [20261211T053857Z-6101](results/runs/20261211T053857Z-6101/summary.json): FAIL, mutation skip-idempotency, detected
- [20261211T054203Z-6102](results/runs/20261211T054203Z-6102/summary.json): FAIL, mutation skip-idempotency, detected
- [20261211T054601Z-6103](results/runs/20261211T054601Z-6103/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T054850Z-6104](results/runs/20261213T054850Z-6104/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T055236Z-6105](results/runs/20261213T055236Z-6105/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T055621Z-6106](results/runs/20261213T055621Z-6106/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T055956Z-6107](results/runs/20261213T055956Z-6107/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T060250Z-6108](results/runs/20261213T060250Z-6108/summary.json): INCONCLUSIVE (drain timeout), mutation skip-idempotency, no verdict
- [20261213T060719Z-6109](results/runs/20261213T060719Z-6109/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T061028Z-6110](results/runs/20261213T061028Z-6110/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T061424Z-6111](results/runs/20261213T061424Z-6111/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T061823Z-6112](results/runs/20261213T061823Z-6112/summary.json): INCONCLUSIVE (drain timeout), mutation skip-idempotency, no verdict
- [20261213T062253Z-6113](results/runs/20261213T062253Z-6113/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T062555Z-6114](results/runs/20261213T062555Z-6114/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T062853Z-6115](results/runs/20261213T062853Z-6115/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T063253Z-6116](results/runs/20261213T063253Z-6116/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T063651Z-6117](results/runs/20261213T063651Z-6117/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T064006Z-6118](results/runs/20261213T064006Z-6118/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T064325Z-6119](results/runs/20261213T064325Z-6119/summary.json): FAIL, mutation skip-idempotency, detected
- [20261213T075456Z-6300](results/runs/20261213T075456Z-6300/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T075836Z-6301](results/runs/20261213T075836Z-6301/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T080227Z-6302](results/runs/20261213T080227Z-6302/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T080544Z-6303](results/runs/20261213T080544Z-6303/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T080847Z-6304](results/runs/20261213T080847Z-6304/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T081158Z-6305](results/runs/20261213T081158Z-6305/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T081518Z-6306](results/runs/20261213T081518Z-6306/summary.json): PASS, mutation commit-offset-first, not detected
- [20261213T081758Z-6307](results/runs/20261213T081758Z-6307/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T082121Z-6308](results/runs/20261213T082121Z-6308/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T082455Z-6309](results/runs/20261213T082455Z-6309/summary.json): FAIL, mutation commit-offset-first, detected
- [20261213T083757Z-6200](results/runs/20261213T083757Z-6200/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T084039Z-6201](results/runs/20261213T084039Z-6201/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T084345Z-6202](results/runs/20261213T084345Z-6202/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T084646Z-6203](results/runs/20261213T084646Z-6203/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T085045Z-6204](results/runs/20261213T085045Z-6204/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T085341Z-6205](results/runs/20261213T085341Z-6205/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T085637Z-6206](results/runs/20261213T085637Z-6206/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T085930Z-6207](results/runs/20261213T085930Z-6207/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T090219Z-6208](results/runs/20261213T090219Z-6208/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T090518Z-6209](results/runs/20261213T090518Z-6209/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T090818Z-6210](results/runs/20261213T090818Z-6210/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T091138Z-6211](results/runs/20261213T091138Z-6211/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T091426Z-6212](results/runs/20261213T091426Z-6212/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T091803Z-6213](results/runs/20261213T091803Z-6213/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T092130Z-6214](results/runs/20261213T092130Z-6214/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T092409Z-6215](results/runs/20261213T092409Z-6215/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T092659Z-6216](results/runs/20261213T092659Z-6216/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T092954Z-6217](results/runs/20261213T092954Z-6217/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T093236Z-6218](results/runs/20261213T093236Z-6218/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T093546Z-6219](results/runs/20261213T093546Z-6219/summary.json): FAIL, mutation skip-inbox, detected
- [20261213T133023Z-1000](results/runs/20261213T133023Z-1000/summary.json): PASS
- [20261213T133353Z-1001](results/runs/20261213T133353Z-1001/summary.json): PASS
- [20261213T133720Z-1002](results/runs/20261213T133720Z-1002/summary.json): PASS
- [20261213T134012Z-1003](results/runs/20261213T134012Z-1003/summary.json): PASS
- [20261213T134257Z-1004](results/runs/20261213T134257Z-1004/summary.json): PASS
- [20261213T134609Z-1005](results/runs/20261213T134609Z-1005/summary.json): PASS
- [20261213T134924Z-1006](results/runs/20261213T134924Z-1006/summary.json): PASS
- [20261213T135236Z-1007](results/runs/20261213T135236Z-1007/summary.json): PASS
- [20261213T135530Z-1008](results/runs/20261213T135530Z-1008/summary.json): PASS
- [20261213T135933Z-1009](results/runs/20261213T135933Z-1009/summary.json): PASS
- [20261213T140301Z-1010](results/runs/20261213T140301Z-1010/summary.json): PASS
- [20261213T140533Z-1011](results/runs/20261213T140533Z-1011/summary.json): PASS
- [20261213T140844Z-1012](results/runs/20261213T140844Z-1012/summary.json): PASS
- [20261213T141207Z-1013](results/runs/20261213T141207Z-1013/summary.json): PASS
- [20261213T141529Z-1014](results/runs/20261213T141529Z-1014/summary.json): PASS
- [20261213T141908Z-1015](results/runs/20261213T141908Z-1015/summary.json): PASS
- [20261213T142323Z-1016](results/runs/20261213T142323Z-1016/summary.json): PASS
- [20261213T142629Z-1017](results/runs/20261213T142629Z-1017/summary.json): PASS
- [20261213T142922Z-1018](results/runs/20261213T142922Z-1018/summary.json): PASS
- [20261213T143216Z-1019](results/runs/20261213T143216Z-1019/summary.json): PASS
- [20261213T143618Z-1020](results/runs/20261213T143618Z-1020/summary.json): PASS
- [20261213T143907Z-1021](results/runs/20261213T143907Z-1021/summary.json): PASS
- [20261213T144226Z-1022](results/runs/20261213T144226Z-1022/summary.json): PASS
- [20261213T144518Z-1023](results/runs/20261213T144518Z-1023/summary.json): PASS
- [20261213T144807Z-1024](results/runs/20261213T144807Z-1024/summary.json): PASS
- [20261213T145231Z-1025](results/runs/20261213T145231Z-1025/summary.json): PASS
- [20261213T145523Z-1026](results/runs/20261213T145523Z-1026/summary.json): PASS
- [20261213T145909Z-1027](results/runs/20261213T145909Z-1027/summary.json): PASS
- [20261213T150217Z-1028](results/runs/20261213T150217Z-1028/summary.json): PASS
- [20261213T150508Z-1029](results/runs/20261213T150508Z-1029/summary.json): PASS
- [20261213T150830Z-1030](results/runs/20261213T150830Z-1030/summary.json): INCONCLUSIVE (fault not applied)
- [20261213T151134Z-1031](results/runs/20261213T151134Z-1031/summary.json): PASS
- [20261213T151513Z-1032](results/runs/20261213T151513Z-1032/summary.json): PASS
- [20261213T151811Z-1033](results/runs/20261213T151811Z-1033/summary.json): PASS
- [20261213T152124Z-1034](results/runs/20261213T152124Z-1034/summary.json): PASS
- [20261213T152527Z-1035](results/runs/20261213T152527Z-1035/summary.json): PASS
- [20261213T152822Z-1036](results/runs/20261213T152822Z-1036/summary.json): PASS
- [20261213T153225Z-1037](results/runs/20261213T153225Z-1037/summary.json): INCONCLUSIVE (fault not applied)
- [20261213T153530Z-1038](results/runs/20261213T153530Z-1038/summary.json): PASS
- [20261213T154003Z-1039](results/runs/20261213T154003Z-1039/summary.json): PASS
- [20261213T154309Z-1040](results/runs/20261213T154309Z-1040/summary.json): PASS
- [20261213T154623Z-1041](results/runs/20261213T154623Z-1041/summary.json): PASS
- [20261213T154943Z-1042](results/runs/20261213T154943Z-1042/summary.json): PASS
- [20261213T155259Z-1043](results/runs/20261213T155259Z-1043/summary.json): PASS
- [20261213T155657Z-1044](results/runs/20261213T155657Z-1044/summary.json): PASS
- [20261213T160005Z-1045](results/runs/20261213T160005Z-1045/summary.json): PASS
- [20261213T160309Z-1046](results/runs/20261213T160309Z-1046/summary.json): PASS
- [20261213T160637Z-1047](results/runs/20261213T160637Z-1047/summary.json): PASS
- [20261213T161059Z-1048](results/runs/20261213T161059Z-1048/summary.json): PASS
- [20261213T161451Z-1049](results/runs/20261213T161451Z-1049/summary.json): PASS

</details>
<!-- results:end -->

The headline runs are `scripts/harness.sh --runs 50 --seed 1000 --duration 120s` on commit `3e34384`. The mutation runs used 20 seeds each for `skip-idempotency` (6100 to 6119) and `skip-inbox` (6200 to 6219), and 10 for `commit-offset-first` (6300 to 6309). The `skip-idempotency` runs ran on harness commit `ab1b525`, which still drained for a fixed 120 s; the other two sets ran on `e6f34d0`, which drains until the backlog stops shrinking.

### Runs that did not pass or did not detect their mutation

- Seeds 1030 and 1037 (headline, fault not applied). Both times the API had been killed and was still restarting when the schedule put a second process fault on it: a kill in 1030, a pause in 1037. Docker refused it because the container was not running, and a fault that fails to apply makes a run inconclusive. The restart was slow because a fault on the API's own database link was active at the same time (a timeout in 1030, connection resets in 1037), so the API most likely failed to start while that fault lasted (its container logs were not kept); the harness keeps starting a container that exits, and the refused fault arrived between two starts. The checker found no violation in either run. The schedule keeps faults on one process apart by their planned length, and a restart can take longer than planned.
- Seeds 6108 and 6112 (`skip-idempotency`, drain timeout). Commit `ab1b525` drained for a fixed 120 s, and in these two runs the backlog was not yet empty when that time ran out, so neither reached a verdict. The drain was then changed to keep waiting while the backlog shrinks (commit `e6f34d0`), and the other two mutation sets ran on that rule.
- Seed 6306 (`commit-offset-first`, not detected). This mutation only shows when the consumer dies between committing its offset and applying the batch, and this run's schedule never kills the consumer.

## What we claim and what we don't

From the committed harness runs: 50 seeded runs of 120 s each under the fault menu above, every one replayable from its seed. The checker found no violation in any of them. 48 passed, with 6,996,733 transfers across those 48 runs, and 2 ended inconclusive, explained under [Results](#results). With a test-only defect switched on, the checker reported it in every `skip-inbox` run (20 of 20), in every `skip-idempotency` run that reached a verdict (18 of 18, 2 inconclusive) and in 9 of 10 `commit-offset-first` runs.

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

- That a run which passes proves the absence of a bug. A run tests one seeded schedule from the fault menu above, on one machine; faults outside that menu, such as disk failures or clock skew, are not tried.
- Exactly-once delivery. Events can reach Kafka and the consumer more than once; the claim is effectively-once effects, as described above.
- Durability of Kafka across a machine or power failure. The broker is a single node with replication factor 1.
- Tamper resistance. The triggers stop the application and its owner role from editing history through normal SQL, but the owner role can disable a trigger, and the app role can set an account's cached balance without writing an entry. The checker's derived-balance check is what would catch the second case.
- Clock-related faults, more than one region, or more than one Postgres node or Kafka broker.
- A performance figure beyond the one recorded benchmark run. It is a single run on one laptop with k6 and the whole stack sharing the machine, so it measures this setup, not a server. The API's connection pool size (32) was chosen from a small sweep (median of three warm runs per size, on one laptop), and the differences between the larger sizes were within run-to-run noise.
- Production readiness. Idempotency keys never expire (so the checker can verify all of them; a real system would expire them after a retention window), authentication is a single API key, and there is no rate limiting.

## Memory

Measured with `docker stats` on Docker Desktop for Mac (VM limit 7.75 GiB), with the dashboard profile on, after a 10,000-transfer burst and while a test client posted about 280 transfers a second for 340 seconds: the seven services used about 2.3 GiB at rest and 3.0 GiB at the highest sample under load. Grafana and Prometheus account for about 1 GiB of that, so the five core services (Postgres, Kafka, API, relay and consumer) used about 1.5 GiB at rest and about 2.2 GiB at their peaks under load. Kafka runs with a fixed 512 MiB heap. The load figure describes the measurement, not a throughput claim.

## Prior work we measured the design against

- [TigerBeetle](https://docs.tigerbeetle.com/): debits and credits as immutable transfers, cached balances on the account, and the rule that retrying a [transfer id](https://docs.tigerbeetle.com/reference/transfer/) with different fields is an error rather than a silent success. Ledgerline applies the same rule to its idempotency keys.
- [Jepsen](https://jepsen.io/): the ok, fail and info classification of client operations, and the insistence that a client not turn a definite failure into an indefinite one. The [PostgreSQL 12.3 analysis](https://jepsen.io/analyses/postgresql-12.3) found anomalies under SERIALIZABLE, which is why Ledgerline relies on explicit locks and constraints at READ COMMITTED instead of on the isolation level.

## How this was built

Ledgerline was built with Claude Code agents, each running as a bot in Orca, and they coordinated through shared task cards and messages. Aurko set the scope and made the key decisions, and the agents did the work. Changes normally went to a separate QA agent before merge. The Project Manager could waive a QA finding and did so once. A comment-only cleanup was merged without a QA review, and three small follow-ups made after a QA pass were not reviewed again.

| Agent | Main model | Job |
|---|---|---|
| Project Manager | Claude Opus 5.5 | Aurko's main point of contact. Planned the work, merged the changes and checked each stage end to end |
| Researcher | Claude Sonnet 5.5 | Read official documentation and prior art before design |
| Architect | Claude Opus 5.5 | Wrote the design and the interface contracts before code |
| Designer | Claude Opus 5.5 | Set the look of the results page and the dashboard |
| Engineer 1 (senior) | Claude Opus 5.5 | Built on separate branches and worktrees, in parallel with Engineer 2 |
| Engineer 2 (junior) | Claude Sonnet 5.5 | Built on separate branches and worktrees, in parallel with Engineer 1 |
| QA Reviewer | Claude Sonnet 5.5 | Independent of both engineers. Ran the branches it was sent, planted defects and gave a pass or a fail |

The usual order of work:

1. Aurko signed off a written plan before anything was built.
2. The work was split into task cards, each saying what had to be true for it to be done.
3. An engineer built the change and wrote its tests.
4. QA passed the branch, or failed it with findings and sent it back unless the Project Manager waived them.
5. The Project Manager merged it and scanned for private data before each push. At the end of each stage, the Project Manager also ran the project from a fresh clone.
6. Routine pushes ran on one standing approval from Aurko to push each change once QA had passed it. Aurko approved the public or irreversible steps beyond that, such as the pull request and the revert.

Three things the checks caught:

- A harness run from a fresh clone ended inconclusive after a Kafka client read an HTTP reply and ran out of memory. Docker on macOS publishes a port on every address even when another process already holds it on 127.0.0.1, so a client can reach that process instead. An engineer reproduced that port behaviour, and the harness now binds every port it publishes to 127.0.0.1.
- QA turned on a deliberate defect that commits Kafka offsets before the database write, and a new version of the consumer kill test still passed. It went back to the engineer. The fixed test failed 5 of 5 runs with the defect on.
- That fixed test passed QA on a Mac, then failed in CI on Linux, where a container that rejoins a Docker network gets a new host port. The merge was reverted on main, the test was fixed, and it came back through a pull request with CI passing.

The repository also has a Claude Code setup, written from the way the team worked: [CLAUDE.md](CLAUDE.md), hooks in [.claude/settings.json](.claude/settings.json) and agent definitions in [.claude/agents/](.claude/agents/).

## Status

| Stage | Contents | State |
|---|---|---|
| 1 | Ledger, idempotent transfer API, checker, concurrency and acceptance tests | Done |
| 2 | Transactional outbox, relay to Kafka, idempotent consumer, reconciliation, Grafana | Done |
| 3 | Seeded fault-injection harness, mutation runs under faults, benchmark, published results | Done |

## Repository layout

| Path | What is in it |
|---|---|
| `ledgerline-schema` | Flyway migrations: tables, triggers and grants |
| `ledgerline-app` | Spring Boot application in three roles: the API (accounts, posting, idempotency, reconciliation), the outbox relay and the consumer |
| `ledgerline-verify` | History format, HTTP client, seeded workload and the invariant checker (plain Java) |
| `ledgerline-it` | Acceptance tests that run the app and then the checker, including the delivery tests that kill the relay and the consumer |
| `ledgerline-harness` | The fault-injection harness: topology, nemesis, schedule, replayer, run loop and the results generator |
| `results` | The result files of the published harness runs (`runs`) and of the recorded benchmark (`bench`) |
| `scripts` | `harness.sh`, `bench.sh` and `results.sh`, the Claude Code hook scripts (`hooks`) and an opt-in git pre-push hook (`git-hooks`) |
| `bench/k6` | The k6 benchmark script |
| `docs` | The results page, a static page that reads `docs/data/results.json` |
| `observability` | Prometheus configuration and the provisioned Grafana dashboard |
| `deploy/postgres/initdb` | Database roles and per-role timeouts |
| `compose.yaml`, `Dockerfile` | The local stack |
