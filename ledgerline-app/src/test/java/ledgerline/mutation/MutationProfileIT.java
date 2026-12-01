package ledgerline.mutation;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.UUID;

import ledgerline.support.ApiClient;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.json.JsonMapper;

/** With skip-idempotency on, one key can post twice: the defect the checker must catch (I3). */
@ActiveProfiles({"api", "mutation"})
@TestPropertySource(properties = "ledgerline.mutation.skip-idempotency=true")
class MutationProfileIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JsonMapper json;

    @Test
    void activeSwitchesAreShownAtActuatorInfo() {
        HttpResponse<String> info = new ApiClient(port).get("/actuator/info");

        assertThat(info.statusCode()).isEqualTo(200);
        assertThat(json.readTree(info.body()).get("mutations").toString()).isEqualTo("[\"skip-idempotency\"]");
    }

    @Test
    void theSameKeyPostsTwoTransfersAndStoresNoKeyRow() {
        ApiClient api = new ApiClient(port);
        String funding = "funding-" + UUID.randomUUID();
        String target = "acct-" + UUID.randomUUID();
        api.put("/v1/accounts/" + funding, "{\"currency\":\"USD\",\"allowOverdraft\":true}");
        api.put("/v1/accounts/" + target, "{\"currency\":\"USD\",\"allowOverdraft\":false}");
        String key = "k-" + UUID.randomUUID();
        String body = """
                {"debitAccountId":"%s","creditAccountId":"%s","amount":10,"currency":"USD"}"""
                .formatted(funding, target);

        HttpResponse<String> first = api.postTransfer(key, body);
        HttpResponse<String> second = api.postTransfer(key, body);

        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(second.statusCode()).isEqualTo(201);
        assertThat(second.headers().firstValue("Idempotent-Replayed")).isEmpty();
        assertThat(count("SELECT count(*) FROM ledger.transfer WHERE idempotency_key = :key", key)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM ledger.idempotency_key WHERE key = :key", key)).isZero();
        // The switch skips the key, never the outbox write, so I6 still sees both transfers.
        assertThat(count("""
                SELECT count(*) FROM ledger.outbox o JOIN ledger.transfer t ON t.id = o.transfer_id
                WHERE t.idempotency_key = :key""", key)).isEqualTo(2);
    }

    private long count(String sql, String key) {
        return jdbc.sql(sql).param("key", key).query(Long.class).single();
    }
}
