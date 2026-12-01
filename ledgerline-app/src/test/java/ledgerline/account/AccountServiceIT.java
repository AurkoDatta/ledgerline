package ledgerline.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import ledgerline.support.PostgresIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AccountServiceIT extends PostgresIntegrationTest {

    @Autowired
    AccountService accounts;

    @Test
    void opensANewAccountWithZeroBalance() {
        String id = "acct-" + UUID.randomUUID();

        OpenAccountResult result = accounts.open(id, "USD", false);

        assertThat(result).isInstanceOf(OpenAccountResult.Created.class);
        assertThat(result.account()).satisfies(a -> {
            assertThat(a.id()).isEqualTo(id);
            assertThat(a.currency()).isEqualTo("USD");
            assertThat(a.allowOverdraft()).isFalse();
            assertThat(a.balance()).isZero();
            assertThat(a.entrySeq()).isZero();
            assertThat(a.createdAt()).isNotNull();
        });
    }

    @Test
    void openingTheSameAccountAgainReturnsTheExistingOne() {
        String id = "acct-" + UUID.randomUUID();
        Account first = accounts.open(id, "USD", true).account();

        OpenAccountResult again = accounts.open(id, "USD", true);

        assertThat(again).isInstanceOf(OpenAccountResult.AlreadyExists.class);
        assertThat(again.account()).isEqualTo(first);
    }

    @Test
    void openingAnExistingIdWithOtherFieldsIsAConflictAndChangesNothing() {
        String id = "acct-" + UUID.randomUUID();
        Account first = accounts.open(id, "USD", false).account();

        assertThat(accounts.open(id, "EUR", false)).isInstanceOf(OpenAccountResult.ExistsDifferent.class);
        assertThat(accounts.open(id, "USD", true)).isInstanceOf(OpenAccountResult.ExistsDifferent.class);
        assertThat(accounts.find(id)).contains(first);
    }

    @Test
    void findsNothingForAnUnknownId() {
        assertThat(accounts.find("missing-" + UUID.randomUUID())).isEmpty();
    }
}
