package ledgerline.recon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import ledgerline.support.ApiClient;
import ledgerline.support.LedgerlinePostgres;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReconApiIT extends PostgresIntegrationTest {

    private static final String NOSTRO = ReconConstants.NOSTRO_ACCOUNT_ID;
    private static final String HEADER = SettlementCsv.HEADER + "\n";

    /** A transfer posted by this class; {@code signed} is the nostro entry's own signed amount. */
    private record Posted(UUID id, LocalDate date, long signed) {
    }

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper json;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Autowired
    ReconRepository repository;

    ApiClient api;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    final List<Posted> posted = new ArrayList<>();
    String customer;
    String other;
    UUID unrelatedTransfer;
    LocalDate day;

    @BeforeAll
    void ledger() {
        api = new ApiClient(port);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        customer = "cust-" + suffix;
        other = "other-" + suffix;
        for (String account : List.of(NOSTRO, customer, other)) {
            int status = api.put("/v1/accounts/" + account, "{\"currency\":\"USD\",\"allowOverdraft\":true}")
                    .statusCode();
            assertThat(status).isIn(200, 201);
        }
        long[] in = {1_000, 2_500, 777};
        long[] out = {400, 1_200, 90};
        for (long amount : in) {
            posted.add(transfer(customer, NOSTRO, amount, amount));
        }
        for (long amount : out) {
            posted.add(transfer(NOSTRO, customer, amount, -amount));
        }
        unrelatedTransfer = transfer(customer, other, 55, 0).id();
        day = posted.get(posted.size() - 1).date();
    }

    private Posted transfer(String debit, String credit, long amount, long nostroSigned) {
        String body = "{\"debitAccountId\":\"%s\",\"creditAccountId\":\"%s\",\"amount\":%d,\"currency\":\"USD\"}"
                .formatted(debit, credit, amount);
        HttpResponse<String> response = api.postTransfer("recon-" + UUID.randomUUID(), body);
        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode node = json.readTree(response.body());
        LocalDate date = OffsetDateTime.parse(node.get("postedAt").asString()).withOffsetSameInstant(ZoneOffset.UTC)
                .toLocalDate();
        return new Posted(UUID.fromString(node.get("transferId").asString()), date, nostroSigned);
    }

    private List<Posted> onDay() {
        return posted.stream().filter(p -> p.date().equals(day)).toList();
    }

    private static String row(String ref, LocalDate date, long signed, UUID transfer) {
        return "%s,%s,%s,%d,USD,%s\n".formatted(ref, date, signed >= 0 ? "C" : "D", Math.abs(signed), transfer);
    }

    private String cleanRows() {
        StringBuilder rows = new StringBuilder();
        int n = 0;
        for (Posted p : onDay()) {
            rows.append(row("BK-" + ++n, p.date(), p.signed(), p.id()));
        }
        return rows.toString();
    }

    private HttpResponse<String> post(String valueDate, String body) {
        return send("POST", "/v1/reconciliations" + (valueDate == null ? "" : "?valueDate=" + valueDate), body,
                "text/csv", true);
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType, boolean key) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (key) {
            request.header("X-Api-Key", LedgerlinePostgres.API_KEY);
        }
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private static Set<String> typeAndRef(JsonNode breaks) {
        return breaks.valueStream()
                .map(b -> b.get("type").asString() + " " + b.get("transferRef").asString())
                .collect(Collectors.toSet());
    }

    @Test
    @Order(1)
    void gaugeReadsTheLatestRunFromTheDatabaseAndIsZeroWhenThereIsNone() {
        // other test classes share this database and may have stored runs of their own
        double expected = jdbc.sql("SELECT drift_amount FROM ledger.recon_run ORDER BY finished_at DESC, id DESC LIMIT 1")
                .query(Long.class).optional().map(Long::doubleValue).orElse(0.0);

        assertThat(drift()).isEqualTo(expected);
    }

    @Test
    @Order(2)
    void aCleanFileHasNoBreaksAndStoresTheRun() {
        String file = HEADER + cleanRows();

        JsonNode body = ok(post(day.toString(), file));

        assertThat(body.propertyNames()).containsExactly("runId", "valueDate", "fileSha256", "rowCount", "matched",
                "breakCount", "driftAmount", "breaks");
        assertThat(body.get("valueDate").asString()).isEqualTo(day.toString());
        assertThat(body.get("rowCount").asInt()).isEqualTo(onDay().size());
        assertThat(body.get("matched").asInt()).isEqualTo(onDay().size());
        assertThat(body.get("breakCount").asInt()).isZero();
        assertThat(body.get("driftAmount").asLong()).isZero();
        assertThat(body.get("breaks")).isEmpty();
        assertThat(body.get("fileSha256").asString()).isEqualTo(sha256Hex(file));
        assertThat(drift()).isZero();
    }

    @Test
    @Order(3)
    void allFourPlantedTypesAreReportedAndNothingElse() {
        List<Posted> day = onDay();
        Posted dropped = day.get(0);
        Posted wrongAmount = day.get(1);
        Posted wrongDate = day.get(2);
        UUID unknown = UUID.randomUUID();
        StringBuilder file = new StringBuilder(HEADER);
        int n = 0;
        for (Posted p : day) {
            n++;
            if (p == dropped) {
                continue;
            }
            long signed = p.signed();
            LocalDate date = p.date();
            if (p == wrongAmount) {
                signed = signed + (signed > 0 ? 30 : -30);
            }
            if (p == wrongDate) {
                date = date.plusDays(1);
            }
            file.append(row("BK-" + n, date, signed, p.id()));
        }
        file.append(row("BK-X", this.day, 4_321, unknown));

        JsonNode body = ok(post(this.day.toString(), file.toString()));

        assertThat(typeAndRef(body.get("breaks"))).containsExactlyInAnyOrder(
                "MISSING_IN_BANK " + dropped.id(), "MISSING_IN_LEDGER " + unknown,
                "AMOUNT_MISMATCH " + wrongAmount.id(), "DATE_MISMATCH " + wrongDate.id());
        long drift = Math.abs(dropped.signed()) + 4_321 + 30 + Math.abs(wrongDate.signed());
        assertThat(body.get("driftAmount").asLong()).isEqualTo(drift);
        assertThat(body.get("matched").asInt()).isEqualTo(day.size() - 3);
        assertThat(body.get("breakCount").asInt()).isEqualTo(4);
        assertThat(body.get("breaks").valueStream().map(b -> b.get("type").asString()).toList())
                .containsExactly("MISSING_IN_BANK", "MISSING_IN_LEDGER", "AMOUNT_MISMATCH", "DATE_MISMATCH");
        JsonNode missingInLedger = body.get("breaks").get(1);
        assertThat(missingInLedger.get("ledgerAmount").isNull()).isTrue();
        assertThat(missingInLedger.get("ledgerDate").isNull()).isTrue();
        assertThat(missingInLedger.get("bankAmount").asLong()).isEqualTo(4_321);
        JsonNode missingInBank = body.get("breaks").get(0);
        assertThat(missingInBank.get("bankRef").isNull()).isTrue();
        assertThat(missingInBank.get("bankAmount").isNull()).isTrue();
        assertThat(drift()).isEqualTo(drift);
    }

    @Test
    @Order(4)
    void theDirectionIsTheNostrosOwnSideSoACustomerSideFileFails() {
        StringBuilder customerSide = new StringBuilder(HEADER);
        int n = 0;
        for (Posted p : onDay()) {
            customerSide.append(row("BK-" + ++n, p.date(), -p.signed(), p.id()));
        }

        JsonNode flipped = ok(post(day.toString(), customerSide.toString()));
        assertThat(flipped.get("breaks")).hasSize(onDay().size());
        assertThat(flipped.get("breaks").valueStream().map(b -> b.get("type").asString()).collect(Collectors.toSet()))
                .containsExactly("AMOUNT_MISMATCH");
        assertThat(flipped.get("matched").asInt()).isZero();

        JsonNode own = ok(post(day.toString(), HEADER + cleanRows()));
        assertThat(own.get("breakCount").asInt()).isZero();
    }

    @Test
    @Order(5)
    void aTransferThatDoesNotTouchTheNostroIsMissingInLedger() {
        String file = HEADER + cleanRows() + row("BK-U", day, 55, unrelatedTransfer);

        JsonNode body = ok(post(day.toString(), file));

        assertThat(typeAndRef(body.get("breaks"))).containsExactly("MISSING_IN_LEDGER " + unrelatedTransfer);
    }

    @Test
    @Order(6)
    void aTransferTheFileNamesIsOnTheLedgerSideWhateverItsDate() {
        LocalDate tomorrow = day.plusDays(1);
        // no movement posted on the request date: only the named ones are on the ledger side
        JsonNode named = ok(post(tomorrow.toString(), HEADER + cleanRows()));
        assertThat(named.get("breakCount").asInt()).isZero();
        assertThat(named.get("matched").asInt()).isEqualTo(onDay().size());

        JsonNode unnamed = ok(post(tomorrow.toString(), HEADER));
        assertThat(unnamed.get("breaks")).isEmpty();
        JsonNode other = ok(post(day.toString(), HEADER));
        assertThat(other.get("breaks")).hasSize(onDay().size());
        assertThat(other.get("breaks").valueStream().map(b -> b.get("type").asString()).collect(Collectors.toSet()))
                .containsExactly("MISSING_IN_BANK");
    }

    @Test
    @Order(7)
    void getReturnsTheBodyThePostReturned() {
        HttpResponse<String> created = post(day.toString(), HEADER + cleanRows() + row("BK-X", day, 9, UUID.randomUUID()));
        assertThat(created.statusCode()).isEqualTo(201);
        String runId = json.readTree(created.body()).get("runId").asString();

        HttpResponse<String> read = send("GET", "/v1/reconciliations/" + runId, null, null, true);

        assertThat(read.statusCode()).isEqualTo(200);
        assertThat(read.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("application/json"));
        assertThat(json.readTree(read.body())).isEqualTo(json.readTree(created.body()));
    }

    @Test
    @Order(8)
    void everyPostIsANewRun() {
        String file = HEADER + cleanRows();
        JsonNode first = ok(post(day.toString(), file));
        JsonNode second = ok(post(day.toString(), file));

        assertThat(second.get("runId")).isNotEqualTo(first.get("runId"));
        assertThat(second.get("fileSha256")).isEqualTo(first.get("fileSha256"));
    }

    @Test
    @Order(9)
    void unknownAndMalformedRunIdsAre404() {
        for (String id : List.of(UUID.randomUUID().toString(), "not-a-uuid")) {
            HttpResponse<String> response = send("GET", "/v1/reconciliations/" + id, null, null, true);
            assertThat(response.statusCode()).isEqualTo(404);
            JsonNode problem = json.readTree(response.body());
            assertThat(problem.get("code").asString()).isEqualTo("RECONCILIATION_NOT_FOUND");
            assertThat(problem.has("outcome")).isFalse();
        }
    }

    @Test
    @Order(10)
    void badInputIs400WithTheLineAndOutcomeNotApplied() {
        String good = "BK-1," + day + ",C,5,USD," + UUID.randomUUID() + "\n";
        List<HttpResponse<String>> responses = List.of(
                post(null, HEADER),
                post("2026-13-40", HEADER),
                post("12/01/2026", HEADER),
                post(day.toString(), "bank_ref,value_date\n"),
                post(day.toString(), HEADER + good + "BK-2," + day + ",C,5,EUR," + UUID.randomUUID() + "\n"),
                post(day.toString(), HEADER + good + good.replace("BK-1", "BK-2")));

        for (HttpResponse<String> response : responses) {
            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            JsonNode problem = json.readTree(response.body());
            assertThat(problem.get("code").asString()).isEqualTo("VALIDATION_FAILED");
            assertThat(problem.get("outcome").asString()).isEqualTo("not_applied");
        }
        assertThat(json.readTree(responses.get(4).body()).get("detail").asString()).startsWith("line 3:");
        assertThat(json.readTree(responses.get(5).body()).get("detail").asString()).startsWith("line 3:");
        assertThat(json.readTree(responses.get(3).body()).get("detail").asString()).startsWith("line 1:");
    }

    @Test
    @Order(11)
    void aBodyOverTenMebibytesIs413() {
        String big = HEADER + "x".repeat(ReconController.MAX_BODY_BYTES);

        HttpResponse<String> response = post(day.toString(), big);

        assertThat(response.statusCode()).isEqualTo(413);
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.get("code").asString()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(problem.get("outcome").asString()).isEqualTo("not_applied");
    }

    @Test
    @Order(12)
    void anotherContentTypeIs415AndNoKeyIs401() {
        assertThat(send("POST", "/v1/reconciliations?valueDate=" + day, "{}", "application/json", true)
                .statusCode()).isEqualTo(415);
        assertThat(send("POST", "/v1/reconciliations?valueDate=" + day, HEADER, "text/csv", false)
                .statusCode()).isEqualTo(401);
    }

    @Test
    @Order(13)
    void aRunAndItsBreaksAreStoredInOneTransaction() {
        long runsBefore = count("ledger.recon_run");
        long breaksBefore = count("ledger.recon_break");
        UUID ref = UUID.randomUUID();
        ReconReport report = new ReconReport(1, 0, List.of(new ReconBreak(BreakType.MISSING_IN_LEDGER, ref,
                "b".repeat(65), null, 5L, null, day)), 5);

        // the break insert violates the bank_ref CHECK, so the run row must go with it
        assertThatThrownBy(() -> tx.executeWithoutResult(status ->
                repository.save(day, new byte[32], Instant.now(), report))).isInstanceOf(RuntimeException.class);

        assertThat(count("ledger.recon_run")).isEqualTo(runsBefore);
        assertThat(count("ledger.recon_break")).isEqualTo(breaksBefore);
    }

    @Test
    @Order(14)
    void theDriftGaugeFollowsTheLatestRun() {
        ok(post(day.toString(), HEADER + cleanRows() + row("BK-X", day, 12_345, UUID.randomUUID())));
        assertThat(drift()).isEqualTo(12_345);

        ok(post(day.toString(), HEADER + cleanRows()));
        assertThat(drift()).isZero();
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private double drift() {
        HttpResponse<String> scrape = send("GET", "/actuator/prometheus", null, null, false);
        return scrape.body().lines()
                .filter(l -> l.startsWith("ledgerline_recon_drift"))
                .map(l -> Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("ledgerline_recon_drift not exported"));
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Order(15)
    void theValueDateRunsFromItsFirstInstantUpToButNotIncludingTheNextDay() throws Exception {
        UUID atStart = postedAt("edge-start", "2031-03-04T00:00:00Z");
        UUID atNextStart = postedAt("edge-next", "2031-03-05T00:00:00Z");

        JsonNode report = ok(post("2031-03-04", HEADER));

        assertThat(typeAndRef(report.get("breaks"))).containsExactly("MISSING_IN_BANK " + atStart);
        assertThat(typeAndRef(ok(post("2031-03-05", HEADER)).get("breaks")))
                .containsExactly("MISSING_IN_BANK " + atNextStart);
    }

    @Test
    @Order(16)
    void getSortsTheBreaksItselfWhateverOrderTheyWereStored() {
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID high = UUID.fromString("80000000-0000-0000-0000-000000000001");
        ReconBreak extra = new ReconBreak(BreakType.MISSING_IN_LEDGER, high, "B-2", null, 5L, null, day);
        ReconBreak extraLow = new ReconBreak(BreakType.MISSING_IN_LEDGER, low, "B-1", null, 6L, null, day);
        ReconBreak missing = new ReconBreak(BreakType.MISSING_IN_BANK, high, null, 7L, null, day, null);
        // stored in the reverse of report order
        ReconReport report = new ReconReport(2, 0, List.of(extra, missing, extraLow), 18);

        ReconRun saved = tx.execute(status -> repository.save(day, new byte[32], Instant.now(), report));
        ReconRun read = repository.find(saved.runId()).orElseThrow();

        assertThat(read.breaks()).extracting(ReconBreak::type, ReconBreak::transferRef).containsExactly(
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_BANK, high),
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_LEDGER, low),
                org.assertj.core.groups.Tuple.tuple(BreakType.MISSING_IN_LEDGER, high));
    }

    /** Posts a nostro transfer, then moves its posted_at to {@code instant} as superuser (triggers off). */
    private UUID postedAt(String key, String instant) throws Exception {
        Posted p = transfer(customer, NOSTRO, 123, 123);
        try (java.sql.Connection c = LedgerlinePostgres.connectAsSuperuser(); java.sql.Statement s = c.createStatement()) {
            s.execute("SET session_replication_role = replica");
            s.execute("UPDATE ledger.transfer SET posted_at = '" + instant + "' WHERE id = '" + p.id() + "'");
        }
        return p.id();
    }

    @Test
    @Order(17)
    void aRunFinishesAfterItStartedByAtLeastTheTimeMatchingTook() {
        ReconReport report = new ReconReport(0, 0, List.of(), 0);

        ReconRun saved = tx.execute(status -> {
            // matching happens inside the transaction, so now() would still be the transaction start
            Instant started = Instant.now();
            jdbc.sql("SELECT pg_sleep(1.2)").query().listOfRows();
            return repository.save(day, new byte[32], started, report);
        });

        Double seconds = jdbc.sql("SELECT extract(epoch FROM finished_at - started_at)::float8 "
                + "FROM ledger.recon_run WHERE id = :id").param("id", saved.runId()).query(Double.class).single();
        assertThat(seconds).isGreaterThanOrEqualTo(1.0);
    }
}
