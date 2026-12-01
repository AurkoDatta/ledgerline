package ledgerline.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import ledgerline.transfer.TransferRequest;
import org.junit.jupiter.api.Test;

class RequestHashTest {

    @Test
    void hashesTheCanonicalFormInTheContractOrder() throws Exception {
        TransferRequest request = new TransferRequest("acct-0001", "acct-0002", 1250, "USD", "inv-77");
        String canonical = "POST /v1/transfers\nacct-0001\nacct-0002\n1250\nUSD\ninv-77";

        assertThat(HexFormat.of().formatHex(RequestHash.of(request))).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void anAbsentReferenceHashesAsAnEmptyString() {
        TransferRequest absent = new TransferRequest("a", "b", 1, "USD", null);
        TransferRequest empty = new TransferRequest("a", "b", 1, "USD", "");

        assertThat(RequestHash.of(absent)).isEqualTo(RequestHash.of(empty)).hasSize(32);
    }

    @Test
    void everyFieldChangesTheHash() {
        TransferRequest base = new TransferRequest("a", "b", 1, "USD", "r");

        assertThat(RequestHash.of(base))
                .isNotEqualTo(RequestHash.of(new TransferRequest("x", "b", 1, "USD", "r")))
                .isNotEqualTo(RequestHash.of(new TransferRequest("a", "x", 1, "USD", "r")))
                .isNotEqualTo(RequestHash.of(new TransferRequest("a", "b", 2, "USD", "r")))
                .isNotEqualTo(RequestHash.of(new TransferRequest("a", "b", 1, "EUR", "r")))
                .isNotEqualTo(RequestHash.of(new TransferRequest("a", "b", 1, "USD", "s")))
                .isNotEqualTo(RequestHash.of(new TransferRequest("b", "a", 1, "USD", "r")));
    }
}
