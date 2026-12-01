package ledgerline.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.UUID;

import ledgerline.support.ApiClient;
import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AccountApiIT extends PostgresIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper json;

    ApiClient api;

    @BeforeEach
    void client() {
        api = new ApiClient(port);
    }

    @Test
    void putCreatesAnAccountWith201() {
        String id = "acct-" + UUID.randomUUID();

        HttpResponse<String> response = api.put("/v1/accounts/" + id, "{\"currency\":\"USD\",\"allowOverdraft\":false}");

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode body = json.readTree(response.body());
        assertThat(body.propertyNames()).containsExactly("id", "currency", "allowOverdraft", "balance", "entrySeq",
                "createdAt");
        assertThat(body.get("id").asString()).isEqualTo(id);
        assertThat(body.get("allowOverdraft").asBoolean()).isFalse();
        assertThat(body.get("balance").asLong()).isZero();
        assertThat(body.get("createdAt").asString()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    }

    @Test
    void putOfAnIdenticalAccountIs200WithTheSameBody() {
        String id = "acct-" + UUID.randomUUID();
        HttpResponse<String> first = api.put("/v1/accounts/" + id, "{\"currency\":\"USD\",\"allowOverdraft\":true}");

        HttpResponse<String> again = api.put("/v1/accounts/" + id, "{\"currency\":\"USD\",\"allowOverdraft\":true}");

        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(json.readTree(again.body())).isEqualTo(json.readTree(first.body()));
    }

    @Test
    void putOfAnExistingIdWithOtherFieldsIs409() {
        String id = "acct-" + UUID.randomUUID();
        api.put("/v1/accounts/" + id, "{\"currency\":\"USD\",\"allowOverdraft\":false}");

        HttpResponse<String> response = api.put("/v1/accounts/" + id, "{\"currency\":\"EUR\",\"allowOverdraft\":false}");

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("ACCOUNT_EXISTS_DIFFERENT");
        assertThat(json.readTree(response.body()).get("outcome").asString()).isEqualTo("not_applied");
        assertThat(json.readTree(api.get("/v1/accounts/" + id).body()).get("currency").asString()).isEqualTo("USD");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"currency\":\"usd\",\"allowOverdraft\":false}",
            "{\"currency\":\"USD\"}",
            "{\"allowOverdraft\":false}",
            "not json"})
    void putWithABadBodyIs400(String body) {
        HttpResponse<String> response = api.put("/v1/accounts/acct-" + UUID.randomUUID(), body);

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void putWithABadIdIs400() {
        HttpResponse<String> response = api.put("/v1/accounts/" + "x".repeat(65),
                "{\"currency\":\"USD\",\"allowOverdraft\":false}");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void getOfAnUnknownAccountIs404() {
        HttpResponse<String> response = api.get("/v1/accounts/nobody-" + UUID.randomUUID());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(json.readTree(response.body()).has("outcome")).isFalse();
    }
}
