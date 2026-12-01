package ledgerline;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import ledgerline.support.ApiClient;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

class ApplicationHealthIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @Test
    void healthEndpointReportsUp() throws Exception {
        HttpResponse<String> response = get("/actuator/health");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void prometheusEndpointIsExposed() throws Exception {
        HttpResponse<String> response = get("/actuator/prometheus");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("hikaricp_connections");
    }

    @Test
    void prometheusExportsThePostedCounterAndTheTransferLatencyHistogram() throws Exception {
        ApiClient api = new ApiClient(port);
        String funding = "funding-" + UUID.randomUUID();
        String target = "acct-" + UUID.randomUUID();
        api.put("/v1/accounts/" + funding, "{\"currency\":\"USD\",\"allowOverdraft\":true}");
        api.put("/v1/accounts/" + target, "{\"currency\":\"USD\",\"allowOverdraft\":false}");
        HttpResponse<String> posted = api.postTransfer("k-" + UUID.randomUUID(), """
                {"debitAccountId":"%s","creditAccountId":"%s","amount":10,"currency":"USD"}"""
                .formatted(funding, target));
        assertThat(posted.statusCode()).isEqualTo(201);

        String metrics = get("/actuator/prometheus").body();

        assertThat(metrics).containsPattern("(?m)^ledgerline_transfers_posted_total(\\{[^}]*})? [1-9]");
        assertThat(metrics).containsPattern(
                "(?m)^http_server_requests_seconds_bucket\\{(?=[^}]*method=\"POST\")(?=[^}]*uri=\"/v1/transfers\")"
                        + "(?=[^}]*le=\"\\+Inf\")[^}]*} [1-9]");
    }

    @Test
    void infoListsNoMutationSwitchesInANormalRun() throws Exception {
        HttpResponse<String> response = get("/actuator/info");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"mutations\":[]");
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
