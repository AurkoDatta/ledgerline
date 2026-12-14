---
name: results
description: Rebuild the README results block and the results page data from the files under results/.
disable-model-invocation: true
---

1. Run `scripts/results.sh`.
2. Show `git diff --stat` and the changed lines of the README results block.
3. If runs that are not committed were counted, list them and say so; never edit a file under `results/runs/` or `results/bench/` by hand.
