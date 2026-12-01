package ledgerline.settlement;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** A generated settlement file and the list of discrepancies planted in it. */
public final class SettlementResult {

    static final String HEADER = "bank_ref,value_date,direction,amount,currency,transfer_ref";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final LocalDate valueDate;
    private final long seed;
    private final List<SettlementRow> rows;
    private final List<PlantedBreak> planted;

    SettlementResult(LocalDate valueDate, long seed, List<SettlementRow> rows, List<PlantedBreak> planted) {
        this.valueDate = valueDate;
        this.seed = seed;
        this.rows = List.copyOf(rows);
        this.planted = List.copyOf(planted);
    }

    public List<PlantedBreak> planted() {
        return planted;
    }

    /** The file body: header and one row per line, {@code \n} line endings, trailing newline. */
    public String csv() {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        rows.forEach(row -> out.append(row.toCsvLine()).append('\n'));
        return out.toString();
    }

    /** The manifest as compact JSON with a fixed field order and explicit nulls, ending in a newline. */
    public String manifestJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("valueDate", valueDate.toString());
        root.put("seed", seed);
        ArrayNode breaks = root.putArray("planted");
        planted.forEach(p -> {
            ObjectNode node = breaks.addObject();
            node.put("type", p.type().name());
            node.put("transferRef", p.transferRef().toString());
            node.put("bankRef", p.bankRef());
            put(node, "ledgerAmount", p.ledgerAmount());
            put(node, "bankAmount", p.bankAmount());
            node.put("ledgerDate", p.ledgerDate() == null ? null : p.ledgerDate().toString());
            node.put("bankDate", p.bankDate() == null ? null : p.bankDate().toString());
        });
        return MAPPER.writeValueAsString(root) + "\n";
    }

    /** Writes the file to {@code file} and the manifest next to it as {@code <file>.planted.json}. */
    public void writeTo(Path file) {
        Path manifest = file.resolveSibling(file.getFileName() + ".planted.json");
        try {
            Files.writeString(file, csv(), StandardCharsets.UTF_8);
            Files.writeString(manifest, manifestJson(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("could not write settlement file " + file, e);
        }
    }

    private static void put(ObjectNode node, String field, Long value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value.longValue());
        }
    }
}
