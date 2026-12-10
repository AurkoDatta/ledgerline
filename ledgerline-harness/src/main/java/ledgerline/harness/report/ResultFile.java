package ledgerline.harness.report;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** One raw result file. Every read of a field fails by file name when the field is missing. */
record ResultFile(String id, String path, JsonNode json) {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    static ResultFile read(Path root, Path file) {
        String path = root.relativize(file).toString().replace('\\', '/');
        try {
            return new ResultFile(file.getParent().getFileName().toString(), path,
                    MAPPER.readTree(Files.readString(file)));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + path, e);
        } catch (JacksonException e) {
            throw new IllegalStateException(path + " is not valid JSON", e);
        }
    }

    JsonNode field(String... names) {
        JsonNode node = json;
        for (String name : names) {
            node = node.get(name);
            if (node == null) {
                throw new IllegalStateException(path + " has no field " + String.join(".", names));
            }
        }
        return node;
    }

    long number(String... names) {
        return numeric(names).asLong();
    }

    double decimal(String... names) {
        return numeric(names).asDouble();
    }

    private JsonNode numeric(String... names) {
        JsonNode node = field(names);
        if (!node.isNumber()) {
            throw new IllegalStateException(path + " field " + String.join(".", names) + " is not a number");
        }
        return node;
    }

    /** The text of a field, or null when it holds JSON null. */
    String text(String... names) {
        JsonNode node = field(names);
        return node.isNull() ? null : node.asString();
    }
}
