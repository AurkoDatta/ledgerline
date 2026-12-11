package ledgerline.consumer;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import ledgerline.relay.TransferPostedTopic;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads the topic on one platform thread. Per poll: one database transaction for the whole batch,
 * then {@code commitSync} of the next offsets, only after that transaction committed. A database
 * error rolls back, seeks every partition back to the batch's first offset and retries. A failed
 * offset commit (for example after the group rebalanced) is logged and the loop carries on: the
 * records come back and the inbox turns them into no-ops.
 */
public class InboxConsumer implements SmartLifecycle {

    static final Duration POLL = Duration.ofMillis(500);
    static final Duration MIN_BACKOFF = Duration.ofMillis(200);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(InboxConsumer.class);

    private final Supplier<Consumer<String, byte[]>> consumers;
    private final TopicCheck topic;
    private final TransactionTemplate transactions;
    private final BatchApplier applier;
    private final MeterRegistry meters;
    private final Counter duplicatesSkipped;
    private final boolean commitOffsetFirst;

    private volatile boolean running;
    private volatile Consumer<String, byte[]> consumer;
    private Thread worker;

    /**
     * @param commitOffsetFirst the commit-offset-first mutation: commit offsets before the database
     *                          transaction, so a crash between the two loses the batch (I6 must notice)
     */
    public InboxConsumer(Supplier<Consumer<String, byte[]>> consumers, TopicCheck topic,
                         TransactionTemplate transactions, BatchApplier applier, MeterRegistry meters,
                         boolean commitOffsetFirst) {
        this.commitOffsetFirst = commitOffsetFirst;
        this.consumers = consumers;
        this.topic = topic;
        this.transactions = transactions;
        this.applier = applier;
        this.meters = meters;
        this.duplicatesSkipped = Counter.builder("ledgerline.consumer.duplicates.skipped")
                .description("Records whose inbox insert hit an existing row, so their effect was not applied again")
                .register(meters);
    }

    /** Makes sure the topic exists before subscribing; a subscription to a missing topic sees it only minutes later. */
    @FunctionalInterface
    public interface TopicCheck {
        void ensureExists() throws InterruptedException;
    }

    @Override
    public synchronized void start() {
        running = true;
        worker = Thread.ofPlatform().name("inbox-consumer").start(this::run);
    }

    @Override
    public synchronized void stop() {
        running = false;
        Consumer<String, byte[]> current = consumer;
        if (current != null) {
            current.wakeup();
        }
        if (worker != null) {
            // wakeup() ends a poll; an interrupt during close() would make the client log errors
            // and skip leaving the group, so interrupt only if the thread is still in a backoff sleep.
            try {
                worker.join(MAX_BACKOFF.toMillis() + 1000);
                if (worker.isAlive()) {
                    worker.interrupt();
                    worker.join(MAX_BACKOFF.toMillis());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void run() {
        Duration backoff = MIN_BACKOFF;
        while (running) {
            try {
                topic.ensureExists();
                consumeUntilStopped();
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (WakeupException e) {
                return;
            } catch (RuntimeException e) {
                log.warn("Inbox consumer failed, restarting it in {} ms: {}", backoff.toMillis(), e.toString());
                if (!sleep(backoff)) {
                    return;
                }
                backoff = next(backoff);
            }
        }
    }

    private void consumeUntilStopped() {
        try (Consumer<String, byte[]> c = consumers.get();
             KafkaClientMetrics metrics = new KafkaClientMetrics(c)) {
            metrics.bindTo(meters);
            consumer = c;
            c.subscribe(List.of(TransferPostedTopic.NAME));
            Duration backoff = MIN_BACKOFF;
            while (running) {
                ConsumerRecords<String, byte[]> records = c.poll(POLL);
                if (records.isEmpty()) {
                    continue;
                }
                if (commitOffsetFirst) {
                    commitOffsets(c, records);
                }
                if (!applyBatch(records)) {
                    seekToBatchStart(c, records);
                    if (!sleep(backoff)) {
                        return;
                    }
                    backoff = next(backoff);
                    continue;
                }
                backoff = MIN_BACKOFF;
                if (!commitOffsetFirst) {
                    commitOffsets(c, records);
                }
            }
        } finally {
            consumer = null;
        }
    }

    /** Steps 2 and 3: one transaction for the batch. Returns false if it rolled back. */
    private boolean applyBatch(ConsumerRecords<String, byte[]> records) {
        try {
            Integer duplicates = transactions.execute(status -> applier.apply(records));
            duplicatesSkipped.increment(duplicates == null ? 0 : duplicates);
            return true;
        } catch (RuntimeException e) {
            if (!DataErrors.isDataError(e)) {
                log.warn("Batch of {} records rolled back, seeking back: {}", records.count(), e.toString());
                return false;
            }
            log.warn("Batch of {} records hit a data error, applying them one at a time: {}",
                    records.count(), e.toString());
            return applyOneByOne(records);
        }
    }

    /**
     * After a data error (a value the database refuses, which no retry can fix), each record gets its
     * own transaction, and the one the database refuses goes to the dead-letter table, so it cannot
     * block its partition. Returns false if a transient error stops this, so the caller seeks back;
     * the records already committed then come back as duplicates.
     */
    private boolean applyOneByOne(ConsumerRecords<String, byte[]> records) {
        int duplicates = 0;
        try {
            for (ConsumerRecord<String, byte[]> record : records) {
                if (!applyAlone(record)) {
                    duplicates++;
                }
            }
        } catch (RuntimeException e) {
            // Counted only for a pass that finishes: after a seek back the same records come round again.
            log.warn("Record-by-record retry stopped, seeking back: {}", e.toString());
            return false;
        }
        duplicatesSkipped.increment(duplicates);
        return true;
    }

    /** Returns false for a duplicate. Throws on a transient error. */
    private boolean applyAlone(ConsumerRecord<String, byte[]> record) {
        try {
            return Boolean.TRUE.equals(transactions.execute(status -> applier.applyOne(record)));
        } catch (RuntimeException e) {
            if (!DataErrors.isDataError(e)) {
                throw e;
            }
            String reason = DataErrors.describe(e);
            log.warn("Record {}-{}@{} refused by the database, dead-lettering it: {}",
                    record.topic(), record.partition(), record.offset(), reason);
            return Boolean.TRUE.equals(transactions.execute(status -> applier.deadLetter(record, reason)));
        }
    }

    private static void seekToBatchStart(Consumer<String, byte[]> c, ConsumerRecords<String, byte[]> records) {
        for (TopicPartition partition : records.partitions()) {
            List<ConsumerRecord<String, byte[]>> inPartition = records.records(partition);
            try {
                c.seek(partition, inPartition.getFirst().offset());
            } catch (IllegalStateException e) {
                // Revoked in the meantime: its new owner starts from the last committed offset anyway.
                log.debug("Partition {} no longer assigned, not seeking", partition);
            }
        }
    }

    /** Step 4. The database already committed, so a failure here only means a harmless redelivery. */
    private static void commitOffsets(Consumer<String, byte[]> c, ConsumerRecords<String, byte[]> records) {
        Map<TopicPartition, OffsetAndMetadata> next = new HashMap<>();
        for (TopicPartition partition : records.partitions()) {
            List<ConsumerRecord<String, byte[]>> inPartition = records.records(partition);
            next.put(partition, new OffsetAndMetadata(inPartition.getLast().offset() + 1));
        }
        try {
            c.commitSync(next);
        } catch (CommitFailedException | RebalanceInProgressException e) {
            log.warn("Offset commit failed after the database commit; the records will be redelivered as no-ops: {}",
                    e.toString());
        }
    }

    private static Duration next(Duration backoff) {
        Duration doubled = backoff.multipliedBy(2);
        return doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
    }

    private boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
