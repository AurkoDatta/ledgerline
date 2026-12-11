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
                case KILL -> topology.startAgain(process(entry));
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
     * The heal phase: ends every fault still active, then sweeps every link and process anyway (no
     * toxic left, every proxy enabled, nothing paused, nothing stopped), waits until every process
     * answers, and finally waits {@code settle}, at least {@link #MIN_SETTLE}.
     */
    public void healAll(Duration settle) {
        for (ActiveFault fault : active()) {
            end(fault);
        }
        for (Link link : Link.values()) {
            if (!link.faultable()) {
                continue;
            }
            Proxy proxy = topology.proxy(link);
            try {
                for (Toxic toxic : proxy.toxics().getAll()) {
                    toxic.remove();
                }
                if (!proxy.isEnabled()) {
                    proxy.enable();
                }
            } catch (IOException e) {
                throw new IllegalStateException("cannot heal link " + link.proxyName(), e);
            }
        }
        for (Target target : Target.values()) {
            if (topology.isPaused(target)) {
                topology.unpause(target);
            }
            if (!topology.isRunning(target)) {
                topology.startAgain(target);
            }
        }
        for (Target target : Target.values()) {
            topology.awaitReady(target);
        }
        sleep(settle.compareTo(MIN_SETTLE) < 0 ? MIN_SETTLE : settle);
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
        Proxy proxy = proxy(entry);
        List<String> names = new ArrayList<>();
        for (ToxicDirection direction : directions(entry)) {
            String name = entry.kind().name().toLowerCase(Locale.ROOT) + "_" + entry.atMs() + "_"
                    + (direction == ToxicDirection.UPSTREAM ? "up" : "down");
            switch (entry.kind()) {
                case LATENCY -> proxy.toxics().latency(name, direction, number(entry, "latencyMs"))
                        .setJitter(entry.params().containsKey("jitterMs") ? number(entry, "jitterMs") : 0);
                case TIMEOUT -> proxy.toxics().timeout(name, direction, number(entry, "timeoutMs"));
                case RESET_PEER -> proxy.toxics().resetPeer(name, direction, 0);
                default -> throw new IllegalArgumentException(entry.kind() + " is not a toxic");
            }
            names.add(name);
        }
        return names;
    }

    private ActiveFault burst(FaultEntry entry) {
        int count = (int) number(entry, "count");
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
        } catch (RuntimeException e) {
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

    private static long number(FaultEntry entry, String key) {
        Object value = entry.params().get(key);
        if (!(value instanceof Number n)) {
            throw new IllegalArgumentException(entry.kind() + " needs a numeric " + key + ", got " + value);
        }
        return n.longValue();
    }

    private static boolean isBurst(FaultKind kind) {
        return kind == FaultKind.DUPLICATE_BURST || kind == FaultKind.REORDER_BURST;
    }

    private static String describe(Exception e) {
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
