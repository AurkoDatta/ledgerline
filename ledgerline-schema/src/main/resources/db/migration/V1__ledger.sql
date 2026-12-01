CREATE SCHEMA ledger;

CREATE TABLE ledger.account (
    id              text COLLATE "C" PRIMARY KEY CHECK (id ~ '^[A-Za-z0-9._:-]{1,64}$'),
    currency        char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    allow_overdraft boolean NOT NULL,
    balance         bigint  NOT NULL DEFAULT 0,   -- credits minus debits, minor units; a cache of the entries
    entry_seq       bigint  NOT NULL DEFAULT 0,   -- number of entries posted to this account
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT account_no_overdraft CHECK (allow_overdraft OR balance >= 0)
);

CREATE TABLE ledger.transfer (
    id                uuid PRIMARY KEY DEFAULT uuidv7(),
    idempotency_key   text COLLATE "C" NOT NULL,
    debit_account_id  text COLLATE "C" NOT NULL REFERENCES ledger.account (id),
    credit_account_id text COLLATE "C" NOT NULL REFERENCES ledger.account (id),
    amount            bigint  NOT NULL CHECK (amount > 0 AND amount <= 1000000000000000),
    currency          char(3) NOT NULL,
    reference         text CHECK (reference IS NULL OR length(reference) BETWEEN 1 AND 64),
    posted_at         timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT transfer_distinct_accounts CHECK (debit_account_id <> credit_account_id)
);
-- Not UNIQUE on purpose: uniqueness of a key lives only in ledger.idempotency_key.
CREATE INDEX transfer_idempotency_key_idx ON ledger.transfer (idempotency_key);
CREATE INDEX transfer_posted_at_idx ON ledger.transfer (posted_at);

CREATE TABLE ledger.entry (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transfer_id   uuid NOT NULL REFERENCES ledger.transfer (id),
    account_id    text COLLATE "C" NOT NULL REFERENCES ledger.account (id),
    direction     char(1) NOT NULL CHECK (direction IN ('D', 'C')),
    amount        bigint  NOT NULL CHECK (amount > 0),
    account_seq   bigint  NOT NULL,   -- account.entry_seq after this entry
    balance_after bigint  NOT NULL,   -- account.balance after this entry
    CONSTRAINT entry_one_per_side UNIQUE (transfer_id, direction),
    CONSTRAINT entry_account_seq_unique UNIQUE (account_id, account_seq)
);

CREATE TABLE ledger.idempotency_key (
    key             text COLLATE "C" PRIMARY KEY CHECK (key ~ '^[A-Za-z0-9_-]{1,128}$'),
    request_hash    bytea    NOT NULL CHECK (length(request_hash) = 32),
    response_status smallint NOT NULL,
    response_body   jsonb    NOT NULL,
    transfer_id     uuid UNIQUE REFERENCES ledger.transfer (id),
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT idempotency_outcome CHECK ((response_status = 201) = (transfer_id IS NOT NULL))
);

-- History is never edited: rows in these tables are written once and kept.
CREATE FUNCTION ledger.reject_change() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog
AS $$
BEGIN
    RAISE EXCEPTION 'ledger.% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER transfer_append_only BEFORE UPDATE OR DELETE ON ledger.transfer
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER transfer_no_truncate BEFORE TRUNCATE ON ledger.transfer
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

CREATE TRIGGER entry_append_only BEFORE UPDATE OR DELETE ON ledger.entry
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER entry_no_truncate BEFORE TRUNCATE ON ledger.entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

CREATE TRIGGER idempotency_key_append_only BEFORE UPDATE OR DELETE ON ledger.idempotency_key
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER idempotency_key_no_truncate BEFORE TRUNCATE ON ledger.idempotency_key
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

-- At commit, every new transfer must have exactly one debit on its debit account and one
-- credit on its credit account, each for the transfer's amount, and both accounts must hold
-- the transfer's currency.
CREATE FUNCTION ledger.check_transfer_balanced() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog
AS $$
DECLARE
    total_entries     bigint;
    matching_entries  bigint;
    matching_accounts bigint;
BEGIN
    SELECT count(*),
           count(*) FILTER (WHERE e.amount = NEW.amount
                              AND ((e.direction = 'D' AND e.account_id = NEW.debit_account_id)
                                OR (e.direction = 'C' AND e.account_id = NEW.credit_account_id)))
      INTO total_entries, matching_entries
      FROM ledger.entry e
     WHERE e.transfer_id = NEW.id;

    SELECT count(*)
      INTO matching_accounts
      FROM ledger.account a
     WHERE a.id IN (NEW.debit_account_id, NEW.credit_account_id)
       AND a.currency = NEW.currency;

    IF total_entries <> 2 OR matching_entries <> 2 OR matching_accounts <> 2 THEN
        RAISE EXCEPTION 'transfer % is not balanced', NEW.id
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER transfer_balanced AFTER INSERT ON ledger.transfer
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger.check_transfer_balanced();

GRANT USAGE ON SCHEMA ledger TO ledgerline_app, ledgerline_checker;

GRANT SELECT, INSERT ON ledger.transfer, ledger.entry, ledger.idempotency_key TO ledgerline_app;
GRANT SELECT, INSERT ON ledger.account TO ledgerline_app;
GRANT UPDATE (balance, entry_seq) ON ledger.account TO ledgerline_app;

GRANT SELECT ON ALL TABLES IN SCHEMA ledger TO ledgerline_checker;
ALTER DEFAULT PRIVILEGES IN SCHEMA ledger GRANT SELECT ON TABLES TO ledgerline_checker;
