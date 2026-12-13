package ledgerline.harness.nemesis;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import ledgerline.harness.nemesis.FaultLog.Phase;
import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.topology.HarnessTopology;
import ledgerline.harness.topology.Link;
import ledgerline.harness.topology.Target;

/**
 * Applies one scheduled fault to the topology and later ends it, logging both to faults.jsonl.
 * Process faults go through Docker, link faults are named Toxiproxy toxics (or a disabled proxy for
 * DOWN), bursts go through {@link Bursts}. Nothing here throws on a fault that fails to apply: the
 * failure is logged with its error, which makes the run INCONCLUSIVE (reason nemesis).
 */
public final class Nemesis {

    /** After a reset or a down link, connection pools took about 4.2 s to work again; heal waits longer. */
    public static final Duration MIN_SETTLE = Duration.ofSeconds(5);

    private final HarnessTopology topology;
    private final Bursts bursts;
    private final FaultLog log;
    private final long burstSeed;
    /** Guarded by itself; apply and end may run on different threads for a process and a link fault. */
    private final List<ActiveFault> active = new ArrayList<>();

    /**
     * @param burstSeed mixed with each burst's start time, so a replayed schedule samples the same records
     */
    public Nemesis(HarnessTopology topology, Bursts bursts, FaultLog log, long burstSeed) {
        this.topology = topology;
        this.bursts = bursts;
        this.log = log;
        this.burstSeed = burstSeed;
    }

    /** One applied fault, to pass back to {@link #end}. */
    public record ActiveFault(FaultEntry entry, List<String> toxicNames, boolean applied) {
    }

    /** Applies the fault now. Bursts are instantaneous: they log start and end here and return ended. */
    public ActiveFault apply(FaultEntry entry) {
        try {
            ActiveFault fault = switch (entry.kind()) {
                case KILL -> {
                    topology.kill(process(entry));
                    yield applied(entry, List.of());
                }
                case PAUSE -> {
                    topology.pause(process(entry));
                    yield applied(entry, List.of());
                }
                case LATENCY, TIMEOUT, RESET_PEER -> applied(entry, addToxics(entry));
                case DOWN -> {
                    proxy(entry).disable();
                    yield applied(entry, List.of());
                }
                case DUPLICATE_BURST, REORDER_BURST -> burst(entry);
            };
            if (!isBurst(entry.kind())) {
                log.write(Phase.START, entry.kind(), entry.target(), entry.params(), null);
                synchronized (active) {
                    active.add(fault);
                }
            }
            return fault;
        } catch (IOException | RuntimeException e) {
            log.write(Phase.START, entry.kind(), entry.target(), entry.params(), describe(e));
            return new ActiveFault(entry, List.of(), false);
        }
    }

    /** Ends a fault: restart after a kill (waiting until ready), unpause, remove toxics, enable the proxy. */
    public void end(ActiveFault fault) {
        if (!fault.applied() || isBurst(fault.entry().kind())) {
            return;
        }
        synchronized (active) {
            if (!active.remove(fault)) {
                return;
            }
        }
        FaultEntry entry = fault.entry();
        try {
            switch (entry.kind()) {
                case KILL -> restart(process(entry));
                case PAUSE -> topology.unpause(process(entry));
                case LATENCY, TIMEOUT, RESET_PEER -> {
                    for (String name : fault.toxicNames()) {
                        proxy(entry).toxics().get(name).remove();
                    }
                }
                case DOWN -> proxy(entry).enable();
                case DUPLICATE_BURST, REORDER_BURST -> throw new IllegalStateException("bursts have no end");
            }
            log.write(Phase.END, entry.kind(), entry.target(), entry.params(), null);
        } catch (IOException | RuntimeException e) {
            log.write(Phase.END, entry.kind(), entry.target(), entry.params(), describe(e));
        }
    }

    /**
     * The heal phase. Ends active link faults and clears every faultable link first (no toxic left,
     * every proxy enabled), because a process restart waits for a ready call that may cross a faulted
     * link. Then ends the remaining faults and sweeps every process (nothing paused, nothing stopped),
     * waits until every process answers, and finally waits {@code settle}, at least {@link #MIN_SETTLE}.
     * It never throws: a step that fails is returned and marks the fault log as having an error, and
     * healing goes on with the other steps.
     */
    public List<String> healAll(Duration settle) {
        List<String> errors = new ArrayList<>();
        // Links first: a process restart waits for a ready call, which may cross a faulted link.
        for (ActiveFault fault : active()) {
            if (isLinkFault(fault.entry().kind())) {
                end(fault);
            }
        }
        for (Link link : Link.values()) {
            if (link.faultable()) {
                attempt(errors, "link " + link.proxyName(), () -> clear(topology.proxy(link)));
            }
        }
        for (ActiveFault fault : active()) {
            end(fault);
        }
        for (Target target : Target.values()) {
            attempt(errors, target.alias(), () -> {
                if (topology.isPaused(target)) {
                    topology.unpause(target);
                }
                if (!topology.isRunning(target)) {
                    restart(target);
                }
            });
        }
        for (Target target : Target.values()) {
            attempt(errors, target.alias() + " ready", () -> topology.awaitReadyRestartingIfExited(target));
        }
        if (!errors.isEmpty()) {
            log.markError();
        }
        sleep(settle.compareTo(MIN_SETTLE) < 0 ? MIN_SETTLE : settle);
        return errors;
    }

    private void restart(Target target) {
        topology.startAgainRestartingIfExited(target);
    }

    private static void clear(Proxy proxy) throws IOException {
        for (Toxic toxic : proxy.toxics().getAll()) {
            toxic.remove();
        }
        if (!proxy.isEnabled()) {
            proxy.enable();
        }
    }

    @FunctionalInterface
    private interface Step {
        void run() throws IOException;
    }

    /** Runs one heal step; a failure is recorded and healing goes on with the rest. */
    private static void attempt(List<String> errors, String what, Step step) {
        try {
            step.run();
        } catch (IOException | RuntimeException e) {
            errors.add(what + ": " + describe(e));
        }
    }

    /** Faults applied and not yet ended. */
    public List<ActiveFault> active() {
        synchronized (active) {
            return List.copyOf(active);
        }
    }

    private ActiveFault applied(FaultEntry entry, List<String> toxicNames) {
        return new ActiveFault(entry, toxicNames, true);
    }

    private List<String> addToxics(FaultEntry entry) throws IOException {
        // Every parameter is read and checked before the first toxic exists, so a bad entry changes nothing.
        Proxy proxy = proxy(entry);
        List<ToxicDirection> directions = directions(entry);
        long latency = entry.kind() == FaultKind.LATENCY ? number(entry, "latencyMs", 1) : 0;
        long jitter = entry.kind() == FaultKind.LATENCY && entry.params().containsKey("jitterMs")
                ? number(entry, "jitterMs", 0) : 0;
        long timeout = entry.kind() == FaultKind.TIMEOUT ? number(entry, "timeoutMs", 0) : 0;
        List<String> names = new ArrayList<>();
        try {
            for (ToxicDirection direction : directions) {
                String name = entry.kind().name().toLowerCase(Locale.ROOT) + "_" + entry.atMs() + "_"
                        + (direction == ToxicDirection.UPSTREAM ? "up" : "down");
                switch (entry.kind()) {
                    case LATENCY -> proxy.toxics().latency(name, direction, latency).setJitter(jitter);
                    case TIMEOUT -> proxy.toxics().timeout(name, direction, timeout);
                    case RESET_PEER -> proxy.toxics().resetPeer(name, direction, 0);
                    default -> throw new IllegalArgumentException(entry.kind() + " is not a toxic");
                }
                names.add(name);
            }
            return names;
        } catch (IOException | RuntimeException e) {
            for (String name : names) {
                try {
                    proxy.toxics().get(name).remove();
                } catch (IOException | RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
    }

    private ActiveFault burst(FaultEntry entry) {
        if (!HarnessTopology.TOPIC.equals(entry.target())) {
            throw new IllegalArgumentException(entry.kind() + " targets " + HarnessTopology.TOPIC + ", got "
                    + entry.target());
        }
        int count = (int) number(entry, "count", 1);
        long seed = burstSeed ^ entry.atMs();
        log.write(Phase.START, entry.kind(), entry.target(), entry.params(), null);
        try {
            int produced = entry.kind() == FaultKind.DUPLICATE_BURST
                    ? bursts.duplicate(seed, count)
                    : bursts.reorder(seed, count);
            Map<String, Object> result = new LinkedHashMap<>(entry.params());
            result.put("produced", produced);
            log.write(Phase.END, entry.kind(), entry.target(), result, null);
            return applied(entry, List.of());
        } catch (RuntimeException | Error e) {
            // A client reading a wrong endpoint runs out of memory: that must end this fault, not its thread.
            log.write(Phase.END, entry.kind(), entry.target(), entry.params(), describe(e));
            return new ActiveFault(entry, List.of(), false);
        }
    }

    static List<ToxicDirection> directions(FaultEntry entry) {
        Object stream = entry.params().get("stream");
        return switch (stream == null ? "both" : stream.toString()) {
            case "both" -> List.of(ToxicDirection.UPSTREAM, ToxicDirection.DOWNSTREAM);
            case "upstream" -> List.of(ToxicDirection.UPSTREAM);
            case "downstream" -> List.of(ToxicDirection.DOWNSTREAM);
            default -> throw new IllegalArgumentException("stream must be both, upstream or downstream, got " + stream);
        };
    }

    static Target process(FaultEntry entry) {
        for (Target target : Target.values()) {
            if (target.alias().equals(entry.target())) {
                return target;
            }
        }
        throw new IllegalArgumentException(entry.kind() + " needs a process target, got " + entry.target());
    }

    static Link link(FaultEntry entry) {
        for (Link link : Link.values()) {
            if (link.proxyName().equals(entry.target())) {
                if (!link.faultable()) {
                    throw new IllegalArgumentException(link.proxyName() + " never gets faults");
                }
                return link;
            }
        }
        throw new IllegalArgumentException(entry.kind() + " needs a link target, got " + entry.target());
    }

    private Proxy proxy(FaultEntry entry) {
        return topology.proxy(link(entry));
    }

    /** A whole-number parameter of at least {@code min}. */
    private static long number(FaultEntry entry, String key, long min) {
        Object value = entry.params().get(key);
        if (!(value instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < min) {
            throw new IllegalArgumentException(entry.kind() + " needs " + key + " as a whole number of at least "
                    + min + ", got " + value);
        }
        return n.longValue();
    }

    private static boolean isLinkFault(FaultKind kind) {
        return switch (kind) {
            case LATENCY, TIMEOUT, RESET_PEER, DOWN -> true;
            default -> false;
        };
    }

    private static boolean isBurst(FaultKind kind) {
        return kind == FaultKind.DUPLICATE_BURST || kind == FaultKind.REORDER_BURST;
    }

    private static String describe(Throwable e) {
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while settling after heal", e);
        }
    }
}
