package ledgerline.it.recon;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import ledgerline.client.Outcome;
import ledgerline.client.RequestResult;
import ledgerline.it.support.AcceptanceDatabase;
import ledgerline.it.support.AcceptanceTest;
import ledgerline.settlement.BreakType;
import ledgerline.settlement.JdbcNostroSource;
import ledgerline.settlement.SettlementGenerator;
import ledgerline.settlement.SettlementResult;
import ledgerline.workload.AccountSpec;
import ledgerline.workload.TransferSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The reconciliation engine against a file the generator wrote from the real ledger: it must report
 * exactly the planted discrepancies and nothing else (DESIGN 4.4, 13.1.4).
 */
class ReconciliationAcceptanceIT extends AcceptanceTest {

    private static final String NOSTRO = JdbcNostroSource.NOSTRO_ACCOUNT_ID;
    private static final int TRANSFERS_PER_DIRECTION = 8;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private LocalDate valueDate;

    @BeforeEach
    void ledgerOnOneUtcDay() {
        // The posting phase must not cross UTC midnight; if it does, start over once on the new date.
        for (int attempt = 1; attempt <= 2; attempt++) {
            AcceptanceDatabase.wipe();
            LocalDate date = postTransfersInAndOutOfTheNostro();
            if (new JdbcNostroSource(AcceptanceDatabase.checkerDataSource()).movementsOn(date).size()
                    == 2 * TRANSFERS_PER_DIRECTION) {
                valueDate = date;
                return;
            }
        }
        throw new AssertionError("the posting phase crossed UTC midnight twice");
    }

    private LocalDate postTransfersInAndOutOfTheNostro() {
        for (AccountSpec account : List.of(new AccountSpec(NOSTRO, "USD", true),
                new AccountSpec("customer-1", "USD", true), new AccountSpec("customer-2", "USD", true))) {
            assertThat(client.createAccount(0, account).outcome()).isEqualTo(Outcome.APPLIED);
        }
        LocalDate last = null;
        for (int i = 1; i <= TRANSFERS_PER_DIRECTION; i++) {
            long amount = 1_000L + 37L * i;
            last = posted(client.transfer(1, new TransferSpec("in-" + i, "customer-1", NOSTRO, amount, "USD", null)));
            last = posted(client.transfer(1, new TransferSpec("out-" + i, NOSTRO, "customer-2", amount + 11, "USD", null)));
        }
        // a transfer that never touches the nostro must stay out of the file
        client.transfer(1, new TransferSpec("internal", "customer-1", "customer-2", 99, "USD", null));
        return last;
    }

    private static LocalDate posted(RequestResult result) {
        assertThat(result.outcome()).isEqualTo(Outcome.APPLIED);
        return OffsetDateTime.parse(result.body().get("postedAt").asString()).withOffsetSameInstant(ZoneOffset.UTC)
                .toLocalDate();
    }

    private SettlementResult generate(long seed, Set<BreakType> plants) {
        return SettlementGenerator.generate(
                new JdbcNostroSource(AcceptanceDatabase.checkerDataSource()), valueDate, seed, plants);
    }

    private JsonNode reconcile(String csv) {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/v1/reconciliations?valueDate=" + valueDate))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "text/csv")
                .header("X-Api-Key", API_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(csv))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            return JSON.readTree(response.body());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theReportEqualsTheManifestForAllFourPlantedTypes(@TempDir Path dir) throws IOException {
        for (long seed : List.of(1L, 42L, 2026L)) {
            Path file = dir.resolve("settlement-" + seed + ".csv");
            generate(seed, EnumSet.allOf(BreakType.class)).writeTo(file);

            JsonNode manifest = JSON.readTree(Files.readString(
                    file.resolveSibling(file.getFileName() + ".planted.json"), StandardCharsets.UTF_8));
            Set<String> planted = manifestPairs(manifest);
            JsonNode report = reconcile(Files.readString(file, StandardCharsets.UTF_8));
            assertSameDetails(manifest, report);

            assertThat(planted).hasSize(4);
            assertThat(reportPairs(report)).as("seed " + seed).isEqualTo(planted);
            assertThat(report.get("breakCount").asInt()).isEqualTo(4);
            assertThat(report.get("matched").asInt()).isEqualTo(2 * TRANSFERS_PER_DIRECTION - 3);
        }
    }

    @Test
    void everyPlantedTypeAloneIsReportedAlone() {
        for (BreakType type : BreakType.values()) {
            SettlementResult result = generate(7L, EnumSet.of(type));

            JsonNode report = reconcile(result.csv());

            assertThat(reportPairs(report)).as(type.name()).isEqualTo(plantedPairs(result));
            assertThat(report.get("breaks")).hasSize(1);
            assertThat(report.get("breaks").get(0).get("type").asString()).isEqualTo(type.name());
        }
    }

    @Test
    void aCleanFileGivesZeroBreaksAndZeroDrift() {
        SettlementResult clean = generate(5L, Set.of());

        JsonNode report = reconcile(clean.csv());

        assertThat(clean.planted()).isEmpty();
        assertThat(report.get("breaks")).isEmpty();
        assertThat(report.get("breakCount").asInt()).isZero();
        assertThat(report.get("driftAmount").asLong()).isZero();
        assertThat(report.get("matched").asInt()).isEqualTo(2 * TRANSFERS_PER_DIRECTION);
        assertThat(report.get("rowCount").asInt()).isEqualTo(2 * TRANSFERS_PER_DIRECTION);
    }

    /** The manifest is unsigned and the report signed, so amounts compare by absolute value. */
    private static void assertSameDetails(JsonNode manifest, JsonNode report) {
        for (JsonNode planted : manifest.get("planted")) {
            String key = planted.get("type").asString() + " " + planted.get("transferRef").asString();
            JsonNode reported = report.get("breaks").valueStream()
                    .filter(b -> key.equals(b.get("type").asString() + " " + b.get("transferRef").asString()))
                    .findFirst().orElseThrow(() -> new AssertionError("not reported: " + key));
            for (String field : List.of("bankRef", "ledgerDate", "bankDate")) {
                assertThat(reported.get(field)).as(key + " " + field).isEqualTo(planted.get(field));
            }
            for (String field : List.of("ledgerAmount", "bankAmount")) {
                assertThat(reported.get(field).isNull()).as(key + " " + field + " null").isEqualTo(planted.get(field).isNull());
                if (!planted.get(field).isNull()) {
                    assertThat(Math.abs(reported.get(field).asLong())).as(key + " " + field)
                            .isEqualTo(planted.get(field).asLong());
                }
            }
        }
    }

    private static Set<String> manifestPairs(JsonNode manifest) {
        List<String> pairs = new ArrayList<>();
        manifest.get("planted").forEach(p -> pairs.add(p.get("type").asString() + " " + p.get("transferRef").asString()));
        return Set.copyOf(pairs);
    }

    private static Set<String> plantedPairs(SettlementResult result) {
        return result.planted().stream().map(p -> p.type() + " " + p.transferRef()).collect(Collectors.toSet());
    }

    private static Set<String> reportPairs(JsonNode report) {
        return report.get("breaks").valueStream()
                .map(b -> b.get("type").asString() + " " + b.get("transferRef").asString())
                .collect(Collectors.toSet());
    }
}
