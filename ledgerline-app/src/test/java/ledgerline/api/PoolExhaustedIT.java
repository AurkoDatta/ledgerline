package ledgerline.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.UUID;

import javax.sql.DataSource;

import ledgerline.support.ApiClient;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** With the pool exhausted a request fails fast as a definite 503 instead of queueing. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=250"})
class PoolExhaustedIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    DataSource dataSource;

    @Autowired
    JsonMapper json;

    @Test
    void noConnectionFromThePoolIs503Unavailable() throws Exception {
        ApiClient api = new ApiClient(port);
        String key = "k-" + UUID.randomUUID();
        String body = TransferApiIT.transfer("a-" + UUID.randomUUID(), "b-" + UUID.randomUUID(), 5);

        HttpResponse<String> response;
        try (Connection held = dataSource.getConnection()) {
            response = api.postTransfer(key, body);
        }

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("1");
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.get("code").asString()).isEqualTo("UNAVAILABLE");
        assertThat(problem.get("outcome").asString()).isEqualTo("not_applied");
        assertThat(api.get("/v1/transfers?idempotencyKey=" + key).statusCode()).isEqualTo(404);
    }
}
