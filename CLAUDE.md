# Ledgerline

A double-entry payments ledger in Java 21 and Postgres: an idempotent transfer API, a transactional outbox relayed to Kafka, an inbox consumer that applies each event once, reconciliation, and a checker that verifies the invariants. A seeded fault-injection harness attacks the running system, and its results are committed under `results/`.

## Build and test

- The build needs JDK 21 (the enforcer refuses any other version) and a running Docker. If the default `java` is another version, prefix every command with `JAVA_HOME=<path to a JDK 21>`.
- `./mvnw -B verify` runs the unit tests, the Postgres integration tests and the acceptance tests in `ledgerline-it`. It takes several minutes. CI's verify job runs `scripts/hooks/test-public-scan.sh`, then this, then the results page test below.
- One integration test: `./mvnw -B -pl ledgerline-it -am verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=LoopbackPortsIT -Dfailsafe.failIfNoSpecifiedTests=false`.
- Harness checks against real containers: `./mvnw -B -Pharness-checks -pl ledgerline-harness -am verify`.
- CI's harness smoke run: `./mvnw -B -Pharness-smoke -pl ledgerline-harness -am verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=HarnessSmokeIT -Dfailsafe.failIfNoSpecifiedTests=false`.
- Results page test: `node --test ledgerline-harness/src/test/js/results-page.test.mjs`.
- The whole stack locally: `docker compose up --build -d --wait`.

Scripts that write records (run them only when asked):

- `scripts/harness.sh --runs 5 --seed 42 --duration 120s` runs a campaign and writes `results/runs/<utc-time>-<seed>/`. `--mutation skip-idempotency|skip-inbox|commit-offset-first` turns on one test-only defect; `--replay results/runs/<id>` reruns a recorded run.
- `scripts/bench.sh` is the recorded k6 benchmark (six 5-minute steps, over 30 minutes; nothing else should run on the machine). `scripts/bench.sh --dry-run` checks the script and keeps nothing.
- `scripts/results.sh` rebuilds the README results block and `docs/data/results.json` from every run under `results/`, your own included. Do not commit local runs by accident.

## Modules

- `ledgerline-schema`: Flyway migrations, triggers and grants.
- `ledgerline-app`: the Spring Boot app in three roles (API, outbox relay, consumer) and the test-only mutation switches.
- `ledgerline-verify`: history format, client, seeded workload and the invariant checker (plain Java).
- `ledgerline-it`: acceptance and delivery tests that run the app, then the checker.
- `ledgerline-harness`: fault-injection harness, results generator and the results page test.

## Invariants that must never break

- Every posted transfer has exactly one debit and one credit of equal amount, and all entries sum to zero.
- One idempotency key produces at most one transfer. The same key with a different body is a 409.
- Entries, transfers and idempotency keys are append-only; the database triggers enforce it. Never relax a trigger or a grant to make a test pass.
- A cached balance equals the sum of the account's entries. A non-overdraft account never goes below zero.
- A transfer and its outbox row commit in one transaction. The relay selects by `published_at IS NULL`, never by a high-water mark on the id.
- The consumer inserts its inbox row and applies the effect in one transaction, then commits Kafka offsets. Each event's effect is applied exactly once.
- A write that fails before `COMMIT` is a 503 with `outcome: "not_applied"`; one that fails during or after `COMMIT` is a 500 with `outcome: "unknown"`. A 503 `KEY_IN_FLIGHT` (another request holds the key past its lock timeout) is also `outcome: "unknown"`. Never turn a definite failure into an unknown one, or the reverse.

The checker (`ledgerline-verify`) tests each of these, and each check has a test that corrupts a database by hand and expects it to fail. A change to a rule changes the checker and that test together.

## Testing rules

- Write the test first for money, parsers and data writes, and watch it fail before the fix.
- Mutation switches work only under the `mutation` Spring profile, and the app refuses to start if one is set without it. Keep it that way. A test that proves a check works must also fail with the matching mutation switched on.
- Tests that start containers publish ports on 127.0.0.1 only (`LoopbackPorts`). Other runs on the same machine may hold common ports.
- No fixed sleeps to hide a race. Wait on a condition with a deadline.
- Never report a test as passing without running it. Docker Desktop for Mac hides some Linux engine behaviour; for Docker-level test changes, also run on a Linux engine.

## Commits

- Conventional commits: `feat:`, `fix:`, `test:`, `docs:`, `chore:`, `refactor:`, `perf:`, `ci:`.
- Author and committer are the project's GitHub noreply address. No `Co-authored-by` or other trailers.
- Nothing personal in a committed file or message: no home-directory paths, no personal email addresses, no tokens or keys.
- Committed files under `results/runs/` and `results/bench/` are records of runs that happened. Never edit or delete them; regenerate the derived README block and `docs/data/results.json` with `scripts/results.sh`.

## Claude Code setup in this repository

- `.claude/settings.json` asks before every `git push`, not before `git commit`: a commit is local and can be undone, and the scan below checks it; a push is public, so a person says yes to it. A headless `claude -p` session can commit here but not push. Before Bash git commands it runs `scripts/hooks/public-scan.sh`. The scan blocks added lines with home paths, emails other than the noreply one, keys and tokens, co-author trailers, and the patterns in your own `.claude/private-patterns.txt` (copy `.claude/private-patterns.example.txt`; the real file is gitignored). It reads that file from this checkout and from the main working tree, so a linked worktree uses the main clone's file; when neither has a pattern, pre-push and by-hand runs print a warning that private patterns were not checked (the Claude hook passes then, and Claude does not see a passing hook's output).
- The Claude hook is best-effort: Claude Code decides from the command text whether it runs, and the script guesses from that text what will be committed or pushed. It scans the staged diff, unstaged tracked changes, untracked files when the command runs `git add`, and every commit on HEAD or a local branch that no remote has. It misses git run in another checkout (`git -C`, `cd`) and a push of some other named commit. For a check on every push from any tool, run `git config core.hooksPath scripts/git-hooks` once; this replaces any hooks you keep in `.git/hooks`. The pre-push hook also scans merge commits and annotated tag messages.
- After an edit to a `.java` file, `scripts/hooks/java-compile.sh` compiles that module offline (a few seconds) and reports the first compiler error. It stays silent without JDK 21 or a populated local Maven repository.
- Before handing work over, scan the branch: `scripts/hooks/public-scan.sh --range main..HEAD`. After changing the scan, run `scripts/hooks/test-public-scan.sh`.
- Subagents are in `.claude/agents/` and the `verify`, `harness` and `results` skills in `.claude/skills/`. Personal settings go in `.claude/settings.local.json` or `CLAUDE.local.md`, both gitignored.
