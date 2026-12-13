package ledgerline.harness.report;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The data file the results page reads, written with sorted keys. */
final class ResultsJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String BLOB = "https://github.com/AurkoDatta/ledgerline/blob/main/";

    private ResultsJson() {}

    static String render(Results results, Totals totals, String resultsCommit, String generatedAt) {
        Map<String, Object> root = new TreeMap<>();
        root.put("generatedAt", generatedAt);
        root.put("resultsCommit", resultsCommit);
        root.put("headline", new TreeMap<>(Map.of(
                "transfers", totals.transfers(),
                "passRuns", totals.passRuns(),
                "failRuns", totals.failRuns(),
                "inconclusiveRuns", totals.inconclusiveRuns(),
                "inconclusive", inconclusive(totals.inconclusive()),
                "violations", totals.violations())));
        root.put("faultsByKind", new TreeMap<>(totals.faultsByKind()));
        root.put("ops", new TreeMap<>(totals.ops()));
        root.put("keys", new TreeMap<>(totals.keys()));
        root.put("mutation", mutation(totals));
        root.put("runs", entries(results.runs()));
        root.put("bench", entries(results.bench()));
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
    }

    /** The value of {@code generatedAt} in an existing file, or null when there is none to keep. */
    static String generatedAt(String json) {
        JsonNode node = MAPPER.readTree(json).get("generatedAt");
        return node == null ? null : node.asString();
    }

    private static Map<String, Object> mutation(Totals totals) {
        Map<String, Object> byKind = new TreeMap<>();
        totals.mutations().forEach((kind, d) -> byKind.put(kind, detection(d)));
        Map<String, Object> mutation = detection(totals.requiredMutations());
        mutation.put("byKind", byKind);
        return mutation;
    }

    private static Map<String, Object> detection(Totals.Detection d) {
        Map<String, Object> map = new TreeMap<>();
        map.put("runs", d.runs());
        map.put("detected", d.detected());
        map.put("inconclusive", inconclusive(d.inconclusive()));
        return map;
    }

    private static List<Object> inconclusive(List<Totals.Inconclusive> runs) {
        return runs.stream().map(run -> (Object) new TreeMap<>(Map.of(
                "reason", run.reason(), "seed", run.seed(), "runId", run.runId()))).toList();
    }

    private static List<Object> entries(List<ResultFile> files) {
        return files.stream().map(file -> {
            Map<String, Object> entry = new TreeMap<>();
            file.json().properties().forEach(p -> entry.put(p.getKey(), sorted(p.getValue())));
            entry.put("link", BLOB + file.path());
            return (Object) entry;
        }).toList();
    }

    private static Object sorted(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> map = new TreeMap<>();
            node.properties().forEach(p -> map.put(p.getKey(), sorted(p.getValue())));
            return map;
        }
        if (node.isArray()) {
            return node.valueStream().map(ResultsJson::sorted).toList();
        }
        return node;
    }
}
