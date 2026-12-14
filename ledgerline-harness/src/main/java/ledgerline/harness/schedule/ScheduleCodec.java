package ledgerline.harness.schedule;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The JSON form of a schedule, written with sorted keys so equal schedules give equal bytes. */
public final class ScheduleCodec {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private ScheduleCodec() {}

    public static String toJson(List<FaultEntry> schedule) {
        ArrayNode array = MAPPER.createArrayNode();
        for (FaultEntry entry : schedule) {
            ObjectNode node = array.addObject();
            node.put("atMs", entry.atMs());
            node.put("durationMs", entry.durationMs());
            node.put("kind", entry.kind().name());
            ObjectNode params = node.putObject("params");
            new TreeMap<>(entry.params()).forEach((name, value) -> params.set(name, MAPPER.valueToTree(value)));
            node.put("target", entry.target());
        }
        return MAPPER.writeValueAsString(array);
    }

    /** Throws {@link IllegalArgumentException} when the text is not a schedule. */
    public static List<FaultEntry> fromJson(String json) {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("schedule is not valid JSON", e);
        }
        if (!root.isArray()) {
            throw new IllegalArgumentException("schedule must be a JSON array");
        }
        List<FaultEntry> schedule = new ArrayList<>();
        for (JsonNode node : root) {
            schedule.add(entry(node));
        }
        return List.copyOf(schedule);
    }

    private static FaultEntry entry(JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("schedule entry must be an object, got " + node);
        }
        long atMs = millis(node, "atMs");
        long durationMs = millis(node, "durationMs");
        FaultKind kind = kind(node);
        String target = target(node, kind);
        JsonNode values = require(node, "params");
        if (!values.isObject()) {
            throw new IllegalArgumentException("schedule params must be an object, got " + values);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        values.properties().forEach(p -> params.put(p.getKey(), value(p.getValue())));
        return new FaultEntry(atMs, kind, target, durationMs, Map.copyOf(params));
    }

    private static FaultKind kind(JsonNode node) {
        String name = text(node, "kind");
        return Arrays.stream(FaultKind.values()).filter(k -> k.name().equals(name)).findFirst()
                .orElseThrow(() -> unknown("kind",
                        Arrays.stream(FaultKind.values()).map(Enum::name).collect(Collectors.joining(", ")), name));
    }

    private static String target(JsonNode node, FaultKind kind) {
        String name = text(node, "target");
        if (!ScheduleGenerator.targets(kind).contains(name)) {
            throw unknown("target for " + kind, String.join(", ", ScheduleGenerator.targets(kind)), name);
        }
        return name;
    }

    private static IllegalArgumentException unknown(String field, String allowed, String got) {
        return new IllegalArgumentException(
                "schedule " + field + " must be one of " + allowed + ", got \"" + got + "\"");
    }

    private static long millis(JsonNode node, String field) {
        JsonNode child = require(node, field);
        if (!child.isIntegralNumber() || !child.canConvertToLong() || child.asLong() < 0) {
            throw new IllegalArgumentException("schedule " + field + " must be a whole number from 0, got " + child);
        }
        return child.asLong();
    }

    private static String text(JsonNode node, String field) {
        JsonNode child = require(node, field);
        if (!child.isString()) {
            throw new IllegalArgumentException("schedule " + field + " must be text, got " + child);
        }
        return child.asString();
    }

    private static Object value(JsonNode node) {
        if (node.isInt()) {
            return node.asInt();
        }
        if (node.isString()) {
            return node.asString();
        }
        throw new IllegalArgumentException("schedule params must be whole numbers or text, got " + node);
    }

    private static JsonNode require(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            throw new IllegalArgumentException("schedule entry is missing " + field);
        }
        return child;
    }
}
