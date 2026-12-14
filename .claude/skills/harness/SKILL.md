---
name: harness
description: Run a short fault-injection harness campaign and summarise it.
disable-model-invocation: true
argument-hint: "[runs] [seed]"
---

1. Arguments, if given: "$ARGUMENTS" (runs, then seed). Run `scripts/harness.sh --runs <runs> --seed <seed> --duration 60s`, with 2 runs and seed 42 when not given. It needs Docker and JDK 21 and takes a few minutes a run.
2. Report the results table it prints: outcome, transfers and violations per run, and the reason for any INCONCLUSIVE run.
3. The runs land in `results/runs/`. They are not recorded results: do not commit them unless asked, and say they will be counted by `scripts/results.sh` while they stay there.
