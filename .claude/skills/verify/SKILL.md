---
name: verify
description: Run the full Ledgerline build and tests the way CI does, and report the result.
---

1. Check that `java -version` (or `$JAVA_HOME/bin/java -version`) reports 21 and that `docker info` succeeds. If either fails, stop and say which.
2. Run `./mvnw -B verify`, then `node --test ledgerline-harness/src/test/js/results-page.test.mjs`.
3. Report the test counts per module and every failure with its first error line. Do not rerun a failed test to get a pass without saying so.
