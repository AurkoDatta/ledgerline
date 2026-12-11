package ledgerline.harness.run;

import java.util.Map;
import java.util.TreeMap;

/**
 * The settings of one run, recorded in run.json and read back by --replay.
 *
 * @param durationMs       length of the fault window
 * @param duplicateFraction share of keys submitted twice at once, so skip-idempotency is caught under faults
 * @param apiPool          the api's connection pool, as configured in the image
 */
public record RunSettings(int accounts, int concurrency, long durationMs, double duplicateFraction, int apiPool,
                          int dockerCpus, double dockerMemoryGiB) {

    public static final int ACCOUNTS = 100;
    public static final int CONCURRENCY = 16;
    public static final double DUPLICATE_FRACTION = 0.01;
    public static final int API_POOL = 32;

    public RunSettings {
        if (accounts < 2 || concurrency < 2 || durationMs < 1 || apiPool < 1) {
            throw new IllegalArgumentException("invalid run settings: accounts " + accounts + ", concurrency "
                    + concurrency + ", durationMs " + durationMs + ", apiPool " + apiPool);
        }
        if (!(duplicateFraction >= 0 && duplicateFraction <= 0.5)) {
            throw new IllegalArgumentException("duplicateFraction must be from 0 to 0.5, got " + duplicateFraction);
        }
    }

    static RunSettings defaults(long durationMs, int dockerCpus, double dockerMemoryGiB) {
        return new RunSettings(ACCOUNTS, CONCURRENCY, durationMs, DUPLICATE_FRACTION, API_POOL, dockerCpus,
                dockerMemoryGiB);
    }

    /** The same settings on another machine: a replay records the Docker VM it actually ran on. */
    RunSettings onDockerVm(int cpus, double memoryGiB) {
        return new RunSettings(accounts, concurrency, durationMs, duplicateFraction, apiPool, cpus, memoryGiB);
    }

    /** The run.json form, keys sorted. */
    Map<String, Object> toJsonMap() {
        Map<String, Object> vm = new TreeMap<>(Map.of("cpus", dockerCpus, "memoryGiB", dockerMemoryGiB));
        Map<String, Object> map = new TreeMap<>();
        map.put("accounts", accounts);
        map.put("concurrency", concurrency);
        map.put("durationMs", durationMs);
        map.put("duplicateFraction", duplicateFraction);
        map.put("apiPool", apiPool);
        map.put("dockerVm", vm);
        return map;
    }
}
