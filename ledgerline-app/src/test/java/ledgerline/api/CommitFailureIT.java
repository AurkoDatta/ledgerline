package ledgerline.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.net.http.HttpResponse;
import java.util.UUID;

import ledgerline.support.ApiClient;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The connection drops after COMMIT reached the database: the server cannot know the outcome and
 * must say so. A retry with the same key then finds the committed transfer and replays it.
 */
class CommitFailureIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @MockitoSpyBean
    PlatformTransactionManager transactions;

    @Autowired
    JsonMapper json;

    @Test
    void anErrorDuringCommitIs500UnknownAndARetryReplaysTheCommittedTransfer() {
        ApiClient api = new ApiClient(port);
        String funding = "funding-" + UUID.randomUUID();
        String target = "acct-" + UUID.randomUUID();
        api.put("/v1/accounts/" + funding, "{\"currency\":\"USD\",\"allowOverdraft\":true}");
        api.put("/v1/accounts/" + target, "{\"currency\":\"USD\",\"allowOverdraft\":false}");
        String key = "k-" + UUID.randomUUID();
        String body = TransferApiIT.transfer(funding, target, 77);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new TransactionSystemException("Connection lost after COMMIT");
        }).doCallRealMethod().when(transactions).commit(any(TransactionStatus.class));

        HttpResponse<String> response = api.postTransfer(key, body);

        assertThat(response.statusCode()).isEqualTo(500);
        JsonNode problem = json.readTree(response.body());
        assertThat(problem.get("code").asString()).isEqualTo("INTERNAL");
        assertThat(problem.get("outcome").asString()).isEqualTo("unknown");

        HttpResponse<String> retry = api.postTransfer(key, body);

        assertThat(retry.statusCode()).isEqualTo(201);
        assertThat(retry.headers().firstValue("Idempotent-Replayed")).contains("true");
    }
}
