package ledgerline.checker;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import ledgerline.checker.I6Data.Account;
import ledgerline.checker.I6Data.Activity;
import ledgerline.checker.I6Data.Downstream;
import ledgerline.checker.I6Data.Ledger;
import ledgerline.checker.I6Data.OutboxEvent;
import ledgerline.checker.I6Data.Totals;
import ledgerline.checker.I6Data.Transfer;
import tools.jackson.databind.JsonNode;

/**
 * I6: every transfer's event is published, delivered once and has its effect applied exactly once
 * (DESIGN 13.1.3). The ledger side and the downstream side are read separately and compared here.
 */
final class I6EffectivelyOnce implements Invariant {

    static final String ID = "I6-effectively-once";

    private static final int EFFECTS_PER_EVENT = 2;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public CheckResult check(CheckContext ctx) {
        if (ctx.downstream().isEmpty()) {
            return CheckResult.skipped(ID);
        }
        Ledger ledger = Db.read(ctx.ledger(), Ledger::read);
        Downstream downstream = Db.read(ctx.downstream().get(), Downstream::read);

        Findings findings = new Findings(ID);
        checkOutbox(ledger, findings);
        checkDelivery(ledger, downstream, findings);
        checkEffects(ledger, downstream, findings);
        checkTotals(ledger, downstream, findings);
        downstream.deadLetters().forEach(id -> findings.add("I6.dead-letter", Long.toString(id)));

        findings.stat("outbox_events", ledger.outbox().size());
        findings.stat("unpublished", ledger.outbox().stream().filter(e -> !e.published()).count());
        findings.stat("inbox_rows", downstream.inboxRows());
        findings.stat("activity_rows", downstream.activityRows());
        findings.stat("dead_letters", downstream.deadLetters().size());
        return findings.build(ledger.transfers().size());
    }

    private static void checkOutbox(Ledger ledger, Findings findings) {
        Set<String> withEvent = new HashSet<>();
        for (OutboxEvent event : ledger.outbox()) {
            withEvent.add(event.transferId());
            Transfer transfer = ledger.transfers().get(event.transferId());
            if (transfer == null || !contentMatches(event, transfer)) {
                findings.add("I6.outbox-content", event.eventId().toString());
            }
            if (!event.published()) {
                findings.add("I6.unpublished", event.eventId().toString());
            }
        }
        ledger.transfers().keySet().stream().filter(id -> !withEvent.contains(id))
                .forEach(id -> findings.add("I6.outbox-missing", id));
    }

    private static boolean contentMatches(OutboxEvent event, Transfer t) {
        JsonNode p = event.payload();
        return event.eventId().toString().equals(text(p, "eventId"))
                && t.id().equals(text(p, "transferId"))
                && t.debit().equals(text(p, "debitAccountId"))
                && t.credit().equals(text(p, "creditAccountId"))
                && p.path("amount").isIntegralNumber() && p.path("amount").asLong() == t.amount()
                && t.currency().equals(text(p, "currency"))
                && java.util.Objects.equals(t.reference(), text(p, "reference"));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    private static void checkDelivery(Ledger ledger, Downstream downstream, Findings findings) {
        Set<UUID> events = new HashSet<>();
        for (OutboxEvent event : ledger.outbox()) {
            events.add(event.eventId());
            if (!downstream.inboxForConsumer().contains(event.eventId())) {
                findings.add("I6.inbox-missing", event.eventId().toString());
            }
        }
        downstream.inboxAll().stream().filter(id -> !events.contains(id))
                .forEach(id -> findings.add("I6.inbox-orphan", id.toString()));
    }

    private static void checkEffects(Ledger ledger, Downstream downstream, Findings findings) {
        Set<UUID> events = new HashSet<>();
        ledger.outbox().forEach(event -> events.add(event.eventId()));
        downstream.activityIds().forEach((eventId, ids) -> {
            if (!events.contains(eventId)) {
                ids.forEach(id -> findings.add("I6.orphan-effect", Long.toString(id)));
            }
        });
        for (OutboxEvent event : ledger.outbox()) {
            String subject = event.eventId().toString();
            List<Activity> rows = downstream.activity().getOrDefault(event.eventId(), List.of());
            if (rows.size() < EFFECTS_PER_EVENT) {
                findings.add("I6.effect-missing", subject);
            } else if (rows.size() > EFFECTS_PER_EVENT) {
                findings.add("I6.effect-duplicate", subject);
            } else if (!effectMatches(rows, ledger.transfers().get(event.transferId()))) {
                findings.add("I6.effect-mismatch", subject);
            }
        }
    }

    /** Exactly (debit account, -amount) and (credit account, +amount), in either row order. */
    private static boolean effectMatches(List<Activity> rows, Transfer t) {
        if (t == null) {
            return false;
        }
        Activity debit = new Activity(t.debit(), -t.amount());
        Activity credit = new Activity(t.credit(), t.amount());
        return (rows.get(0).equals(debit) && rows.get(1).equals(credit))
                || (rows.get(0).equals(credit) && rows.get(1).equals(debit));
    }

    private static void checkTotals(Ledger ledger, Downstream downstream, Findings findings) {
        Set<String> accounts = new HashSet<>(ledger.accounts().keySet());
        accounts.addAll(downstream.totals().keySet());
        Account none = new Account(0, 0);
        Totals noTotals = new Totals(0, 0);
        for (String id : accounts) {
            Account account = ledger.accounts().getOrDefault(id, none);
            Totals totals = downstream.totals().getOrDefault(id, noTotals);
            if (totals.net() != account.balance() || totals.eventCount() != account.entrySeq()) {
                findings.add("I6.totals-mismatch", id);
            }
        }
    }
}
