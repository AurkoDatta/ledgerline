package ledgerline.support;

/** Builds the outbox, inbox and effect rows a clean delivery of every transfer would leave behind. */
public final class DeliveryFixture {

    private DeliveryFixture() {}

    /** Publishes, delivers and applies every transfer in the ledger, each exactly once. */
    public static void deliverAll() {
        ScratchLedger.run("""
                WITH ev AS (SELECT id AS tid, uuidv7() AS e FROM ledger.transfer)
                INSERT INTO ledger.outbox (event_id, transfer_id, event_type, payload, published_at)
                SELECT ev.e, t.id, 'TransferPosted',
                       jsonb_build_object('eventId', ev.e, 'eventType', 'TransferPosted', 'version', 1,
                                          'transferId', t.id, 'debitAccountId', t.debit_account_id,
                                          'creditAccountId', t.credit_account_id, 'amount', t.amount,
                                          'currency', t.currency, 'reference', t.reference,
                                          'postedAt', t.posted_at),
                       now()
                FROM ledger.transfer t JOIN ev ON ev.tid = t.id""");
        ScratchLedger.run("""
                INSERT INTO downstream.inbox (consumer, event_id, topic, partition, kafka_offset)
                SELECT 'ledgerline-downstream', event_id, 'ledger.transfer-posted.v1', 0, id FROM ledger.outbox""");
        ScratchLedger.run("""
                INSERT INTO downstream.account_activity (event_id, transfer_id, account_id, signed_amount, posted_at)
                SELECT o.event_id, t.id, t.debit_account_id, -t.amount, t.posted_at
                FROM ledger.outbox o JOIN ledger.transfer t ON t.id = o.transfer_id
                UNION ALL
                SELECT o.event_id, t.id, t.credit_account_id, t.amount, t.posted_at
                FROM ledger.outbox o JOIN ledger.transfer t ON t.id = o.transfer_id""");
        ScratchLedger.run("""
                INSERT INTO downstream.account_totals (account_id, net, event_count)
                SELECT account_id, sum(signed_amount), count(*) FROM downstream.account_activity
                GROUP BY account_id""");
    }
}
