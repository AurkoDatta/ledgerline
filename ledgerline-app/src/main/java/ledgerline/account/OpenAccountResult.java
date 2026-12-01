package ledgerline.account;

/** What happened when an account was opened by id. */
public sealed interface OpenAccountResult {

    Account account();

    record Created(Account account) implements OpenAccountResult {
    }

    /** An account with this id and the same fields already existed. */
    record AlreadyExists(Account account) implements OpenAccountResult {
    }

    /** An account with this id exists with other fields; it is returned unchanged. */
    record ExistsDifferent(Account account) implements OpenAccountResult {
    }
}
