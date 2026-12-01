-- Stage 2: the transactional outbox in ledger, and the consumer's inbox and effect in downstream.
-- No backfill: transfers posted before this migration have no outbox row.

CREATE TABLE ledger.outbox (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id     uuid NOT NULL UNIQUE DEFAULT uuidv7(),
    transfer_id  uuid NOT NULL UNIQUE REFERENCES ledger.transfer (id),
    event_type   text NOT NULL CHECK (event_type = 'TransferPosted'),
    payload      jsonb NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);
CREATE INDEX outbox_unpublished_idx ON ledger.outbox (id) WHERE published_at IS NULL;

-- The only change an outbox row ever takes: published_at from null to a time, once.
CREATE FUNCTION ledger.outbox_publish_once() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog
AS $$
BEGIN
    IF OLD.published_at IS NULL
       AND NEW.published_at IS NOT NULL
       AND (NEW.id, NEW.event_id, NEW.transfer_id, NEW.event_type, NEW.payload, NEW.created_at)
           IS NOT DISTINCT FROM
           (OLD.id, OLD.event_id, OLD.transfer_id, OLD.event_type, OLD.payload, OLD.created_at) THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'ledger.outbox allows only setting published_at once'
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER outbox_publish_once BEFORE UPDATE ON ledger.outbox
    FOR EACH ROW EXECUTE FUNCTION ledger.outbox_publish_once();
CREATE TRIGGER outbox_no_delete BEFORE DELETE ON ledger.outbox
    FOR EACH ROW EXECUTE FUNCTION ledger.reject_change();
CREATE TRIGGER outbox_no_truncate BEFORE TRUNCATE ON ledger.outbox
    FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_change();

GRANT SELECT, INSERT ON ledger.outbox TO ledgerline_app;

GRANT USAGE ON SCHEMA ledger TO ledgerline_relay;
GRANT SELECT ON ledger.outbox TO ledgerline_relay;
GRANT UPDATE (published_at) ON ledger.outbox TO ledgerline_relay;

-- Stands in for another service's database: nothing here refers to ledger.
CREATE SCHEMA downstream;

-- consumer is always the consumer group id, ledgerline-downstream.
CREATE TABLE downstream.inbox (
    consumer     text NOT NULL,
    event_id     uuid NOT NULL,
    topic        text NOT NULL,
    partition    int  NOT NULL,
    kafka_offset bigint NOT NULL,
    received_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

-- The effect. event_id is not UNIQUE here, for the same reason as transfer.idempotency_key:
-- the inbox is the one place that removes duplicates, so the skip-inbox mutation can show it.
CREATE TABLE downstream.account_activity (
    id            bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id      uuid NOT NULL,
    transfer_id   uuid NOT NULL,
    account_id    text COLLATE "C" NOT NULL,
    signed_amount bigint NOT NULL,
    posted_at     timestamptz NOT NULL
);
CREATE INDEX account_activity_event_idx ON downstream.account_activity (event_id);

-- A non-idempotent running total, so a duplicate effect changes a number. Updated by design.
CREATE TABLE downstream.account_totals (
    account_id  text COLLATE "C" PRIMARY KEY,
    net         bigint NOT NULL,
    event_count bigint NOT NULL
);

CREATE TABLE downstream.dead_letter (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    topic        text NOT NULL,
    partition    int  NOT NULL,
    kafka_offset bigint NOT NULL,
    raw_value    bytea,
    error        text NOT NULL,
    received_at  timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION downstream.reject_change() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path = pg_catalog
AS $$
BEGIN
    RAISE EXCEPTION 'downstream.% is append-only: % is not allowed', TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER inbox_append_only BEFORE UPDATE OR DELETE ON downstream.inbox
    FOR EACH ROW EXECUTE FUNCTION downstream.reject_change();
CREATE TRIGGER inbox_no_truncate BEFORE TRUNCATE ON downstream.inbox
    FOR EACH STATEMENT EXECUTE FUNCTION downstream.reject_change();

CREATE TRIGGER account_activity_append_only BEFORE UPDATE OR DELETE ON downstream.account_activity
    FOR EACH ROW EXECUTE FUNCTION downstream.reject_change();
CREATE TRIGGER account_activity_no_truncate BEFORE TRUNCATE ON downstream.account_activity
    FOR EACH STATEMENT EXECUTE FUNCTION downstream.reject_change();

CREATE TRIGGER dead_letter_append_only BEFORE UPDATE OR DELETE ON downstream.dead_letter
    FOR EACH ROW EXECUTE FUNCTION downstream.reject_change();
CREATE TRIGGER dead_letter_no_truncate BEFORE TRUNCATE ON downstream.dead_letter
    FOR EACH STATEMENT EXECUTE FUNCTION downstream.reject_change();

GRANT USAGE ON SCHEMA downstream TO ledgerline_consumer, ledgerline_checker;

GRANT SELECT, INSERT ON downstream.inbox, downstream.account_activity, downstream.dead_letter
    TO ledgerline_consumer;
GRANT SELECT, INSERT, UPDATE ON downstream.account_totals TO ledgerline_consumer;

GRANT SELECT ON ALL TABLES IN SCHEMA downstream TO ledgerline_checker;
ALTER DEFAULT PRIVILEGES IN SCHEMA downstream GRANT SELECT ON TABLES TO ledgerline_checker;
