package ledgerline.recon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import ledgerline.api.ApiProblem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SettlementCsvTest {

    private static final String HEADER = "bank_ref,value_date,direction,amount,currency,transfer_ref\n";
    private static final String ID1 = "01900000-0000-7000-8000-000000000001";
    private static final String ID2 = "01900000-0000-7000-8000-000000000002";

    @Test
    void parsesRowsAndSignsAmountsByDirection() {
        List<BankRow> rows = SettlementCsv.parse(HEADER
                + "BNK-1,2026-12-01,C,500,USD," + ID1 + "\n"
                + "BNK-2,2026-12-01,D,700,USD," + ID2 + "\n");

        assertThat(rows).containsExactly(
                new BankRow("BNK-1", LocalDate.of(2026, 12, 1), 500, UUID.fromString(ID1)),
                new BankRow("BNK-2", LocalDate.of(2026, 12, 1), -700, UUID.fromString(ID2)));
    }

    @Test
    void headerOnlyFileIsEmpty() {
        assertThat(SettlementCsv.parse(HEADER)).isEmpty();
    }

    @Test
    void finalNewlineIsOptional() {
        assertThat(SettlementCsv.parse(HEADER + "B,2026-12-01,C,5,USD," + ID1)).hasSize(1);
    }

    @Test
    void acceptsTheMaximumAmount() {
        assertThat(SettlementCsv.parse(HEADER + "B,2026-12-01,C,1000000000000000,USD," + ID1 + "\n").get(0)
                .signedAmount()).isEqualTo(1_000_000_000_000_000L);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "'bank_ref,value_date,direction,amount,currency'|1",
            "'bank_ref,value_date,direction,amount,currency,transfer_ref,x'|1",
            "''|1",
            "'Bank_ref,value_date,direction,amount,currency,transfer_ref'|1"})
    void wrongHeaderIsRejectedOnLineOne(String header, int line) {
        assertThatThrownBy(() -> SettlementCsv.parse(header + "\n"))
                .isInstanceOfSatisfying(ApiProblem.class, e -> assertThat(e.getMessage()).startsWith("line " + line));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "B,2026-12-01,C,5,USD|too few fields",
            "B,2026-12-01,C,5,USD," + ID1 + ",x|too many fields",
            ",2026-12-01,C,5,USD," + ID1 + "|empty bank_ref",
            "B x,2026-12-01,C,5,USD," + ID1 + "|bad bank_ref",
            "B,2026-13-01,C,5,USD," + ID1 + "|bad month",
            "B,2026-12-1,C,5,USD," + ID1 + "|short date",
            "B,2026-12-01,X,5,USD," + ID1 + "|bad direction",
            "B,2026-12-01,c,5,USD," + ID1 + "|lowercase direction",
            "B,2026-12-01,C,0,USD," + ID1 + "|zero amount",
            "B,2026-12-01,C,-5,USD," + ID1 + "|negative amount",
            "B,2026-12-01,C,5.5,USD," + ID1 + "|decimal amount",
            "B,2026-12-01,C,1000000000000001,USD," + ID1 + "|over the cap",
            "B,2026-12-01,C,99999999999999999999,USD," + ID1 + "|overflowing amount",
            "B,2026-12-01,C,5,EUR," + ID1 + "|other currency",
            "B,2026-12-01,C,5,usd," + ID1 + "|lowercase currency",
            "B,2026-12-01,C,5,USD,not-a-uuid|bad transfer_ref",
            "B,2026-12-01,C,5,USD,1-1-1-1-1|short form uuid"})
    void aBadRowNamesItsLine(String row, String why) {
        String body = HEADER + "OK,2026-12-01,C,5,USD," + ID2 + "\n" + row + "\n";

        assertThatThrownBy(() -> SettlementCsv.parse(body)).as(why)
                .isInstanceOfSatisfying(ApiProblem.class, e -> {
                    assertThat(e.getMessage()).startsWith("line 3:");
                    assertThat(e.toProblem().status()).isEqualTo(400);
                    assertThat(e.toProblem().code()).isEqualTo("VALIDATION_FAILED");
                });
    }

    @Test
    void aBlankLineIsABadRow() {
        assertThatThrownBy(() -> SettlementCsv.parse(HEADER + "\n" + "B,2026-12-01,C,5,USD," + ID1 + "\n"))
                .isInstanceOfSatisfying(ApiProblem.class, e -> assertThat(e.getMessage()).startsWith("line 2:"));
    }

    @Test
    void aRepeatedTransferRefNamesTheSecondLine() {
        String body = HEADER + "B1,2026-12-01,C,5,USD," + ID1 + "\nB2,2026-12-01,D,6,USD," + ID1 + "\n";

        assertThatThrownBy(() -> SettlementCsv.parse(body))
                .isInstanceOfSatisfying(ApiProblem.class, e -> assertThat(e.getMessage())
                        .startsWith("line 3:").contains("repeated"));
    }

    @Test
    void anUppercaseTransferRefIsAcceptedAndReadAsTheSameId() {
        List<BankRow> rows = SettlementCsv.parse(HEADER + "B,2026-12-01,C,5,USD," + ID1.toUpperCase() + "\n");

        assertThat(rows.get(0).transferRef()).isEqualTo(UUID.fromString(ID1));
    }
}
