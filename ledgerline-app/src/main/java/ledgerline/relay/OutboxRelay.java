package ledgerline.relay;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import ledgerline.outbox.OutboxEvent;
import ledgerline.outbox.OutboxRepository;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox rows to Kafka, one batch per transaction: lock unpublished rows, send them all,
 * wait for every acknowledgement, then mark them published and commit. Any failed send rolls the
 * batch back, so its rows go out again on a later pass. A crash after the send and before the commit
 * republishes the batch; the consumer's inbox removes those duplicates.
 *
 * <p>The transaction stays open across the send. It holds only outbox row locks, and the relay
 * role's {@code transaction_timeout} (30 s) is above {@code delivery.timeout.ms} (15 s).
 */
public class OutboxRelay implements SmartLifecycle {

    static final int BATCH_SIZE = 200;
    static final Duration IDLE_SLEEP = Duration.ofMillis(100);
    static final Duration MIN_BACKOFF = Duration.ofMillis(200);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(5);
    /** Longer than delivery.timeout.ms, so the producer reports every failure before this wait gives up. */
    static final Duration ACK_WAIT = RelaySettings.DELIVERY_TIMEOUT.plusSeconds(5);

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxRepository outbox;
    private final TransactionTemplate transactions;
    private final Supplier<Producer<String, String>> producers;
    private final TopicCheck topic;

    private volatile boolean running;
    private Thread worker;
    private Producer<String, String> producer;

    public OutboxRelay(OutboxRepository outbox, TransactionTemplate transactions,
                       Supplier<Producer<String, String>> producers, TopicCheck topic) {
        this.outbox = outbox;
        this.transactions = transactions;
        this.producers = producers;
        this.topic = topic;
    }

    /** Makes sure the topic exists before the first send. */
    @FunctionalInterface
    public interface TopicCheck {
        void ensureExists() throws InterruptedException;
    }

    @Override
    public synchronized void start() {
        running = true;
        worker = Thread.ofPlatform().name("outbox-relay").start(this::loop);
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(ACK_WAIT.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeProducer();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        boolean topicReady = false;
        Duration backoff = MIN_BACKOFF;
        while (running) {
            try {
                if (!topicReady) {
                    topic.ensureExists();
                    topicReady = true;
                }
                int published = publishBatch();
                backoff = MIN_BACKOFF;
                if (published == 0) {
                    Thread.sleep(IDLE_SLEEP);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                // A missing table, a refused connection or an unreachable broker are all transient here.
                // The topic may be what went missing (a wiped broker), so check it again before the next send.
                topicReady = false;
                log.warn("Outbox relay pass failed, retrying in {} ms: {}", backoff.toMillis(), e.toString());
                if (!sleep(backoff)) {
                    return;
                }
                Duration doubled = backoff.multipliedBy(2);
                backoff = doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
            }
        }
    }

    /** One transaction. Returns the number of rows published, 0 when there was nothing to send. */
    int publishBatch() {
        Integer published = transactions.execute(status -> {
            List<OutboxEvent> batch = outbox.lockUnpublished(BATCH_SIZE);
            if (batch.isEmpty()) {
                return 0;
            }
            sendAll(batch);
            outbox.markPublished(batch.stream().map(OutboxEvent::id).toList());
            return batch.size();
        });
        return published == null ? 0 : published;
    }

    private void sendAll(List<OutboxEvent> batch) {
        Producer<String, String> p = producer();
        try {
            List<Future<RecordMetadata>> acks = new ArrayList<>(batch.size());
            for (OutboxEvent event : batch) {
                acks.add(p.send(record(event)));
            }
            long deadline = System.nanoTime() + ACK_WAIT.toNanos();
            for (Future<RecordMetadata> ack : acks) {
                ack.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RelaySendException("Interrupted while waiting for acknowledgements", e);
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            // A fresh producer after any failure, so no half-failed producer state carries into the retry.
            closeProducer();
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            throw new RelaySendException("Send failed; batch rolled back", cause);
        }
    }

    private static ProducerRecord<String, String> record(OutboxEvent event) {
        ProducerRecord<String, String> record = new ProducerRecord<>(
                TransferPostedTopic.NAME, event.transferId().toString(), event.payload());
        record.headers()
                .add(new RecordHeader("event-id", event.eventId().toString().getBytes(StandardCharsets.UTF_8)))
                .add(new RecordHeader("event-type", event.eventType().getBytes(StandardCharsets.UTF_8)));
        return record;
    }

    private synchronized Producer<String, String> producer() {
        if (producer == null) {
            producer = producers.get();
        }
        return producer;
    }

    private synchronized void closeProducer() {
        if (producer != null) {
            try {
                producer.close(Duration.ZERO);
            } catch (RuntimeException e) {
                log.debug("Closing the producer failed", e);
            }
            producer = null;
        }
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

    /** Thrown inside the batch transaction so it rolls back. */
    static final class RelaySendException extends RuntimeException {
        RelaySendException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
