package ledgerline.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SettlementGeneratorTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final EnumSet<BreakType> ALL = EnumSet.allOf(BreakType.class);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static List<NostroMovement> movements(int count) {
        List<NostroMovement> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new NostroMovement(
                    new UUID(0x0190_0000_0000_7000L, 1000L + i),
                    Instant.parse("2026-12-01T00:00:00Z").plusSeconds(i * 60L),
                    i % 2 == 0 ? Direction.C : Direction.D,
                    1_000L + i * 7L,
                    "USD"));
        }
        return list;
    }

    private static NostroSource source(List<NostroMovement> list) {
        return date -> list;
    }

    private static List<String> dataRows(SettlementResult result) {
        List<String> lines = Arrays.asList(result.csv().split("\n", -1));
        assertThat(lines.get(0)).isEqualTo("bank_ref,value_date,direction,amount,currency,transfer_ref");
        assertThat(lines.get(lines.size() - 1)).isEmpty();
        return lines.subList(1, lines.size() - 1);
    }

    @Test
    void cleanRunListsEveryMovementAndPlantsNothing() {
        List<NostroMovement> list = movements(12);
        SettlementResult result = SettlementGenerator.generate(source(list), DAY, 7L, Set.of());

        List<String> rows = dataRows(result);
        assertThat(rows).hasSize(12);
        Set<String> refs = rows.stream().map(r -> r.split(",")[5]).collect(Collectors.toSet());
        assertThat(refs).isEqualTo(list.stream().map(m -> m.transferId().toString()).collect(Collectors.toSet()));
        for (String row : rows) {
            assertThat(row.split(",")[1]).isEqualTo("2026-12-01");
        }
        assertThat(result.planted()).isEmpty();
        assertThat(MAPPER.readTree(result.manifestJson()).get("planted")).isEmpty();
    }

    @Test
    void emptyDayGivesHeaderOnly() {
        SettlementResult result = SettlementGenerator.generate(source(List.of()), DAY, 1L, Set.of());
        assertThat(result.csv()).isEqualTo("bank_ref,value_date,direction,amount,currency,transfer_ref\n");
    }

    @Test
    void eachPlantedTypeAppearsOnceAndMatchesTheFile() {
        List<NostroMovement> list = movements(20);
        SettlementResult result = SettlementGenerator.generate(source(list), DAY, 42L, ALL);

        assertThat(result.planted()).extracting(PlantedBreak::type)
                .containsExactly(BreakType.MISSING_IN_BANK, BreakType.MISSING_IN_LEDGER,
                        BreakType.AMOUNT_MISMATCH, BreakType.DATE_MISMATCH);
        assertThat(new HashSet<>(result.planted().stream().map(PlantedBreak::transferRef).toList())).hasSize(4);

        List<String[]> rows = dataRows(result).stream().map(r -> r.split(",")).toList();
        assertThat(rows).hasSize(20 - 1 + 1);
        for (PlantedBreak p : result.planted()) {
            String ref = p.transferRef().toString();
            List<String[]> match = rows.stream().filter(r -> r[5].equals(ref)).toList();
            NostroMovement m = list.stream().filter(x -> x.transferId().equals(p.transferRef())).findFirst()
                    .orElse(null);
            switch (p.type()) {
                case MISSING_IN_BANK -> {
                    assertThat(match).isEmpty();
                    assertThat(p.ledgerAmount()).isEqualTo(m.amount());
                    assertThat(p.bankRef()).isNull();
                }
                case MISSING_IN_LEDGER -> {
                    assertThat(m).isNull();
                    assertThat(match).hasSize(1);
                    assertThat(match.get(0)[0]).isEqualTo(p.bankRef());
                    assertThat(Long.parseLong(match.get(0)[3])).isEqualTo(p.bankAmount());
                    assertThat(p.ledgerAmount()).isNull();
                }
                case AMOUNT_MISMATCH -> {
                    assertThat(match).hasSize(1);
                    assertThat(Long.parseLong(match.get(0)[3])).isEqualTo(p.bankAmount()).isNotEqualTo(m.amount());
                    assertThat(p.ledgerAmount()).isEqualTo(m.amount());
                    assertThat(match.get(0)[1]).isEqualTo("2026-12-01");
                }
                case DATE_MISMATCH -> {
                    assertThat(match).hasSize(1);
                    assertThat(LocalDate.parse(match.get(0)[1])).isEqualTo(p.bankDate())
                            .isIn(DAY.minusDays(1), DAY.plusDays(1));
                    assertThat(p.ledgerDate()).isEqualTo(DAY);
                    assertThat(Long.parseLong(match.get(0)[3])).isEqualTo(m.amount());
                }
            }
        }
        // every other movement is listed untouched
        Set<UUID> planted = result.planted().stream().map(PlantedBreak::transferRef).collect(Collectors.toSet());
        for (NostroMovement m : list) {
            if (!planted.contains(m.transferId())) {
                String[] row = rows.stream().filter(r -> r[5].equals(m.transferId().toString())).findFirst()
                        .orElseThrow();
                assertThat(row[1]).isEqualTo("2026-12-01");
                assertThat(row[2]).isEqualTo(m.direction().name());
                assertThat(Long.parseLong(row[3])).isEqualTo(m.amount());
            }
        }
    }

    @Test
    void manifestListsEachPlantExactlyOnceWithFixedFields() throws IOException {
        SettlementResult result = SettlementGenerator.generate(source(movements(10)), DAY, 3L, ALL);
        JsonNode planted = MAPPER.readTree(result.manifestJson()).get("planted");

        assertThat(planted).hasSize(4);
        Set<String> types = new HashSet<>();
        planted.forEach(n -> types.add(n.get("type").asString()));
        assertThat(types).containsExactlyInAnyOrder("MISSING_IN_BANK", "MISSING_IN_LEDGER", "AMOUNT_MISMATCH",
                "DATE_MISMATCH");
        planted.forEach(n -> assertThat(n.propertyNames()).containsExactly("type", "transferRef", "bankRef",
                "ledgerAmount", "bankAmount", "ledgerDate", "bankDate"));
        assertThat(result.manifestJson()).doesNotContain("\r").endsWith("}\n");
    }

    @Test
    void sameSeedGivesByteIdenticalFileAndManifest(@TempDir Path dir) throws IOException {
        List<NostroMovement> list = movements(30);
        Path a = dir.resolve("a/settlement.csv");
        Path b = dir.resolve("b/settlement.csv");
        Files.createDirectories(a.getParent());
        Files.createDirectories(b.getParent());

        // the second run sees the same movements in reverse order
        List<NostroMovement> reversed = new ArrayList<>(list);
        java.util.Collections.reverse(reversed);
        SettlementGenerator.generate(source(list), DAY, 99L, ALL).writeTo(a);
        SettlementGenerator.generate(source(reversed), DAY, 99L, ALL).writeTo(b);

        assertThat(Files.readAllBytes(a)).isEqualTo(Files.readAllBytes(b));
        Path manifestA = a.resolveSibling("settlement.csv.planted.json");
        Path manifestB = b.resolveSibling("settlement.csv.planted.json");
        assertThat(Files.readAllBytes(manifestA)).isEqualTo(Files.readAllBytes(manifestB));
    }

    @Test
    void differentSeedChangesFileAndManifest() {
        List<NostroMovement> list = movements(30);
        SettlementResult one = SettlementGenerator.generate(source(list), DAY, 1L, ALL);
        SettlementResult two = SettlementGenerator.generate(source(list), DAY, 2L, ALL);
        assertThat(one.csv()).isNotEqualTo(two.csv());
        assertThat(one.manifestJson()).isNotEqualTo(two.manifestJson());
    }

    @Test
    void writesManifestNextToFile(@TempDir Path dir) {
        Path file = dir.resolve("bank-2026-12-01.csv");
        SettlementGenerator.generate(source(movements(5)), DAY, 5L, Set.of(BreakType.MISSING_IN_BANK)).writeTo(file);
        assertThat(file).exists();
        assertThat(dir.resolve("bank-2026-12-01.csv.planted.json")).exists();
    }

    @Test
    void bankRefsAreUnique() {
        SettlementResult result = SettlementGenerator.generate(source(movements(200)), DAY, 11L, ALL);
        List<String> refs = dataRows(result).stream().map(r -> r.split(",")[0]).toList();
        assertThat(new HashSet<>(refs)).hasSameSizeAs(refs);
    }

    @Test
    void rejectsMovementOnAnotherDate() {
        List<NostroMovement> list = new ArrayList<>(movements(3));
        list.add(new NostroMovement(UUID.randomUUID(), Instant.parse("2026-12-02T00:00:00Z"), Direction.D, 5L, "USD"));
        assertThatThrownBy(() -> SettlementGenerator.generate(source(list), DAY, 1L, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsTooFewMovementsForRequestedPlants() {
        assertThatThrownBy(() -> SettlementGenerator.generate(source(movements(2)), DAY, 1L, ALL))
                .isInstanceOf(IllegalArgumentException.class);
        // an extra row needs no movement
        SettlementResult onlyExtra =
                SettlementGenerator.generate(source(List.of()), DAY, 1L, Set.of(BreakType.MISSING_IN_LEDGER));
        assertThat(onlyExtra.planted()).hasSize(1);
        assertThat(dataRows(onlyExtra)).hasSize(1);
    }

    @Test
    void equalTimestampsOrderByTransferIdInAnyInputOrder() {
        Instant same = Instant.parse("2026-12-01T12:00:00Z");
        List<NostroMovement> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new NostroMovement(new UUID(1L, 50L - i), same, Direction.C, 10L + i, "USD"));
        }
        List<NostroMovement> reversed = new ArrayList<>(list);
        java.util.Collections.reverse(reversed);
        assertThat(SettlementGenerator.generate(source(list), DAY, 8L, ALL).csv())
                .isEqualTo(SettlementGenerator.generate(source(reversed), DAY, 8L, ALL).csv());
    }

    @Test
    void amountMismatchStaysWithinTheAmountRange() {
        long max = 1_000_000_000_000_000L;
        for (long seed = 0; seed < 50; seed++) {
            List<NostroMovement> list = List.of(
                    new NostroMovement(new UUID(1L, 1L), Instant.parse("2026-12-01T01:00:00Z"), Direction.C, max, "USD"));
            PlantedBreak planted = SettlementGenerator.generate(source(list), DAY, seed,
                    Set.of(BreakType.AMOUNT_MISMATCH)).planted().get(0);
            assertThat(planted.bankAmount()).isBetween(1L, max).isNotEqualTo(max);
        }
    }

    @Test
    void rejectsDuplicateTransferIds() {
        NostroMovement m = movements(1).get(0);
        assertThatThrownBy(() -> SettlementGenerator.generate(source(List.of(m, m)), DAY, 1L, Set.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("duplicate");
    }

    @Test
    void rejectsNullArguments() {
        assertThatThrownBy(() -> SettlementGenerator.generate(source(List.of()), null, 1L, Set.of()))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("valueDate");
        assertThatThrownBy(() -> SettlementGenerator.generate(source(List.of()), DAY, 1L, null))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("plants");
    }

    @Test
    void movementAmountAboveTheLedgerCapIsRejected() {
        assertThatThrownBy(() -> new NostroMovement(UUID.randomUUID(), Instant.parse("2026-12-01T00:00:00Z"),
                Direction.C, NostroMovement.MAX_AMOUNT + 1, "USD")).isInstanceOf(IllegalArgumentException.class);
    }
}
