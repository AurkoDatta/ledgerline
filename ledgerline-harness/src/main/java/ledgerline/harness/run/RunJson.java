package ledgerline.harness.run;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import ledgerline.harness.run.HarnessOptions.Mutation;
import ledgerline.harness.schedule.ScheduleCodec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads and writes the JSON files of a run. Every object is written from a sorted map, so a rerun
 * with the same inputs diffs cleanly; files end with a newline.
 */
final class RunJson {

    static final JsonMapper JSON = JsonMapper.builder().build();

    private RunJson() {
    }

    /** What a run records about itself besides its plan. */
    record Context(String runId, String gitCommit, boolean gitDirty, Instant startedAt, List<String> args,
                   Map<String, String> imageDigests, Map<String, String> versions, List<String> activeSwitches) {
    }

    static void writeRunJson(Path file, RunPlan plan, Context context) {
        Map<String, Object> run = new TreeMap<>();
        run.put("runId", context.runId());
        run.put("seed", plan.seed());
        run.put("workloadSeed", plan.workloadSeed());
        run.put("scheduleSeed", plan.scheduleSeed());
        run.put("gitCommit", context.gitCommit());
        run.put("gitDirty", context.gitDirty());
        run.put("startedAt", context.startedAt().toString());
        run.put("args", context.args());
        run.put("imageDigests", new TreeMap<>(context.imageDigests()));
        run.put("versions", new TreeMap<>(context.versions()));
        run.put("settings", plan.settings().toJsonMap());
        run.put("mutation", plan.mutation().map(Mutation::flag).orElse(null));
        run.put("activeSwitches", context.activeSwitches());
        run.put("schedule", JSON.readTree(ScheduleCodec.toJson(plan.schedule())));
        write(file, run);
    }

    /** The plan of a recorded run, for --replay: seed, derived seeds, settings, mutation and schedule as written. */
    static RunPlan readPlan(Path runJson) {
        JsonNode run;
        try {
            run = JSON.readTree(Files.readString(runJson, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + runJson, e);
        }
        JsonNode s = required(run, "settings");
        JsonNode vm = required(s, "dockerVm");
        RunSettings settings = new RunSettings(required(s, "accounts").asInt(), required(s, "concurrency").asInt(),
                required(s, "durationMs").asLong(), required(s, "duplicateFraction").asDouble(),
                required(s, "apiPool").asInt(), required(vm, "cpus").asInt(), required(vm, "memoryGiB").asDouble());
        JsonNode mutation = required(run, "mutation");
        return new RunPlan(required(run, "seed").asLong(), required(run, "workloadSeed").asLong(),
                required(run, "scheduleSeed").asLong(), settings,
                mutation.isNull() ? Optional.empty() : Optional.of(Mutation.parse(mutation.asString())),
                ScheduleCodec.fromJson(JSON.writeValueAsString(required(run, "schedule"))));
    }

    static void write(Path file, Object value) {
        try {
            Files.writeString(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n",
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
    }

    private static JsonNode required(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) {
            throw new IllegalArgumentException("run.json has no " + field);
        }
        return value;
    }
}
