-- Stage 2: reconciliation runs against the bank settlement file. A run and its breaks are
-- inserted in one transaction after matching, so neither table is ever updated.

CREATE TABLE ledger.recon_run (
    id            uuid PRIMARY KEY DEFAULT uuidv7(),
    value_date    date   NOT NULL,
    file_sha256   bytea  NOT NULL CHECK (length(file_sha256) = 32),
    row_count     int    NOT NULL CHECK (row_count >= 0),
    matched_count int    NOT NULL CHECK (matched_count >= 0),
    break_count   int    NOT NULL CHECK (break_count >= 0),
    drift_amount  bigint NOT NULL CHECK (drift_amount >= 0),
    started_at    timestamptz NOT NULL,
    finished_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recon_run_finished_at_idx ON ledger.recon_run (finished_at);

CREATE TABLE ledger.recon_break (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id        uuid NOT NULL REFERENCES ledger.recon_run (id),
    type          text NOT NULL CHECK (type IN ('MISSING_IN_BANK', 'MISSING_IN_LEDGER', 'AMOUNT_MISMATCH', 'DATE_MISMATCH')),
    transfer_ref  uuid NOT NULL,
    bank_ref      text CHECK (bank_ref IS NULL OR length(bank_ref) BETWEEN 1 AND 64),
    ledger_amount bigint,   -- signed; NULL for MISSING_IN_LEDGER
    bank_amount   bigint,   -- signed; NULL for MISSING_IN_BANK
    ledger_date   date,
    bank_date     date
);
CREATE INDEX recon_break_run_idx ON ledger.recon_break (run_id);

CREATE TRIGGER recon_run_append_only BEFORE UPDATE OR DELETE ON ledger.recon_run
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER recon_run_no_truncate BEFORE TRUNCATE ON ledger.recon_run
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

CREATE TRIGGER recon_break_append_only BEFORE UPDATE OR DELETE ON ledger.recon_break
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER recon_break_no_truncate BEFORE TRUNCATE ON ledger.recon_break
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

GRANT SELECT, INSERT ON ledger.recon_run, ledger.recon_break TO ledgerline_app;
