# Fixture

Text above the block stays.

<!-- results:begin -->
| Measure | Result |
|---|---|
| Runs (PASS / FAIL / INCONCLUSIVE) | [1 / 1 / 1](results/runs); inconclusive: drain-timeout, seed 3 |
| Transfers across PASS runs | [15,060](results/runs) |
| Faults applied | [KILL 4, PAUSE 1, LATENCY 3, TIMEOUT 1, RESET_PEER 1, DOWN 1, DUPLICATE_BURST 1, REORDER_BURST 1](results/runs) |
| Client operations ok / fail / indefinite | [28,102 / 151 / 177](results/runs) |
| Keys still indefinite after retries: total, applied, not applied | [113, 86, 27](results/runs) |
| Invariant violations | [2](results/runs) |
| Mutation runs | [violations detected in 1 of 2 runs that reached a verdict](results/runs) |
| Sustained transfers per second and client-side p99 | [500 per second, p99 13 ms](results/bench/20261206T090000Z/settings.json) on Apple M4 Pro, 24 GB; Docker VM 10 CPUs, 16 GiB; API pool 16 |

<details>
<summary>Raw output of each run</summary>

- [20261205T101500Z-1](results/runs/20261205T101500Z-1/summary.json): PASS
- [20261205T102000Z-2](results/runs/20261205T102000Z-2/summary.json): FAIL
- [20261205T102500Z-3](results/runs/20261205T102500Z-3/summary.json): INCONCLUSIVE (drain-timeout)
- [20261205T103000Z-4](results/runs/20261205T103000Z-4/summary.json): FAIL, mutation skip-idempotency, detected
- [20261205T103500Z-5](results/runs/20261205T103500Z-5/summary.json): PASS, mutation skip-inbox, not detected

</details>
<!-- results:end -->

Text below the block stays.
