package ledgerline.harness.run;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.SplittableRandom;

import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.schedule.FaultEntry;
import ledgerline.harness.schedule.FaultKind;
import ledgerline.harness.schedule.ScheduleConfig;
import ledgerline.harness.schedule.ScheduleGenerator;

/**
 * Everything that decides what a run does: its seed and the two seeds derived from it, the settings,
 * the mutation switch and the fault schedule. A new run derives the rest from the seed; a replay
 * takes all of it from the recorded run.json and never regenerates the schedule.
 */
public record RunPlan(long seed, long workloadSeed, long scheduleSeed, RunSettings settings,
                      Optional<Mutation> mutation, List<FaultEntry> schedule) {

    public RunPlan {
        schedule = List.copyOf(schedule);
    }

    /** A new run: workload seed then schedule seed, in that order, from {@code SplittableRandom(seed)}. */
    public static RunPlan fresh(long seed, RunSettings settings, Optional<Mutation> mutation, Set<FaultKind> kinds) {
        SplittableRandom root = new SplittableRandom(seed);
        long workloadSeed = root.nextLong();
        long scheduleSeed = root.nextLong();
        ScheduleConfig config = new ScheduleConfig(settings.durationMs(), kinds);
        return new RunPlan(seed, workloadSeed, scheduleSeed, settings, mutation,
                ScheduleGenerator.generate(scheduleSeed, config));
    }
}
