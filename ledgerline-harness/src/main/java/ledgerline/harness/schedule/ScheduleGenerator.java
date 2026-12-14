package ledgerline.harness.schedule;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Builds a fault schedule from a seed. Process faults and link faults each fill one slot, so at
 * most one of each is active at a time; bursts are instantaneous and fill neither.
 */
public final class ScheduleGenerator {

    private static final List<FaultKind> PROCESS_KINDS = List.of(FaultKind.KILL, FaultKind.PAUSE);
    private static final List<FaultKind> LINK_KINDS =
            List.of(FaultKind.LATENCY, FaultKind.TIMEOUT, FaultKind.RESET_PEER, FaultKind.DOWN);
    private static final List<FaultKind> BURST_KINDS =
            List.of(FaultKind.DUPLICATE_BURST, FaultKind.REORDER_BURST);
    private static final List<String> PROCESSES = List.of("postgres", "api", "relay", "consumer");
    private static final List<String> LINKS =
            List.of("client_api", "api_pg", "relay_pg", "consumer_pg", "relay_kafka", "consumer_kafka");
    private static final List<String> STREAMS = List.of("both", "upstream", "downstream");
    private static final String TOPIC = "ledger.transfer-posted.v1";

    private static final long MIN_DURATION_MS = 2_000;

    private ScheduleGenerator() {}

    public static List<FaultEntry> generate(long scheduleSeed, ScheduleConfig config) {
        SplittableRandom root = new SplittableRandom(scheduleSeed);
        List<FaultEntry> schedule = new ArrayList<>();
        fillSlot(schedule, root.split(), config, PROCESS_KINDS, PROCESSES);
        fillSlot(schedule, root.split(), config, LINK_KINDS, LINKS);
        addBursts(schedule, root.split(), config);
        schedule.sort(Comparator.comparingLong(FaultEntry::atMs).thenComparing(e -> e.kind().name()));
        return List.copyOf(schedule);
    }

    private static void fillSlot(List<FaultEntry> schedule, SplittableRandom random, ScheduleConfig config,
            List<FaultKind> slot, List<String> targets) {
        List<FaultKind> kinds = allowed(slot, config);
        if (kinds.isEmpty()) {
            return;
        }
        long at = between(random, 1_000, 5_000);
        while (config.faultWindowMs() - at >= MIN_DURATION_MS) {
            FaultKind kind = pick(random, kinds);
            String target = pick(random, targets);
            long longest = Math.min(maxDurationMs(kind), config.faultWindowMs() - at);
            long duration = between(random, MIN_DURATION_MS, longest);
            schedule.add(new FaultEntry(at, kind, target, duration, params(random, kind)));
            at += duration + between(random, 1_000, 5_000);
        }
    }

    private static void addBursts(List<FaultEntry> schedule, SplittableRandom random, ScheduleConfig config) {
        List<FaultKind> kinds = allowed(BURST_KINDS, config);
        if (kinds.isEmpty()) {
            return;
        }
        for (long at = between(random, 5_000, 15_000); at <= config.faultWindowMs();
                at += between(random, 5_000, 15_000)) {
            FaultKind kind = pick(random, kinds);
            schedule.add(new FaultEntry(at, kind, TOPIC, 0, params(random, kind)));
        }
    }

    /** The targets a fault of this kind may name, from the same lists generation picks from. */
    static List<String> targets(FaultKind kind) {
        return switch (kind) {
            case KILL, PAUSE -> PROCESSES;
            case LATENCY, TIMEOUT, RESET_PEER, DOWN -> LINKS;
            case DUPLICATE_BURST, REORDER_BURST -> List.of(TOPIC);
        };
    }

    private static long maxDurationMs(FaultKind kind) {
        return switch (kind) {
            case KILL -> 10_000;
            case PAUSE -> 20_000;
            case LATENCY, TIMEOUT, RESET_PEER, DOWN -> 15_000;
            case DUPLICATE_BURST, REORDER_BURST -> 0;
        };
    }

    private static Map<String, Object> params(SplittableRandom random, FaultKind kind) {
        return switch (kind) {
            case KILL, PAUSE, DOWN -> Map.of();
            case LATENCY -> {
                int latency = (int) between(random, 50, 2_000);
                int jitter = (int) between(random, 0, latency / 2);
                yield Map.of("latencyMs", latency, "jitterMs", jitter, "stream", pick(random, STREAMS));
            }
            case TIMEOUT -> Map.of(
                    "timeoutMs", (int) between(random, 1_000, 10_000), "stream", pick(random, STREAMS));
            case RESET_PEER -> Map.of("stream", pick(random, STREAMS));
            case DUPLICATE_BURST, REORDER_BURST -> Map.of("count", (int) between(random, 10, 200));
        };
    }

    /** Kinds of one slot that the config allows, in declaration order so a seed always picks the same. */
    private static List<FaultKind> allowed(List<FaultKind> slot, ScheduleConfig config) {
        return Arrays.stream(FaultKind.values())
                .filter(k -> slot.contains(k) && config.kinds().contains(k))
                .toList();
    }

    private static long between(SplittableRandom random, long min, long max) {
        return random.nextLong(min, max + 1);
    }

    private static <T> T pick(SplittableRandom random, List<T> values) {
        return values.get(random.nextInt(values.size()));
    }
}
