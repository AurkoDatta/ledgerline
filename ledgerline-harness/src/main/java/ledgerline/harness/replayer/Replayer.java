package ledgerline.harness.replayer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.CloseOptions;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * Re-produces records that are already on a topic, duplicated or shuffled, keeping key, value and
 * headers byte for byte. It reads with {@code assign()}, so it joins no group and commits nothing.
 * Bursts on one replayer run one at a time, because its Kafka consumer allows a single thread and the
 * run loop may start two bursts that overlap. A burst that fails closes both clients, so a client left
 * in a bad state (or still reading a wrong endpoint) is never used again; the next burst opens new ones.
 */
public final class Replayer implements AutoCloseable {

    private static final Duration READ_LIMIT = Duration.ofSeconds(60);

    private final String bootstrapServers;
    private final String topic;
    /** Both clients are null from a failed burst until the next one. */
    private KafkaConsumer<byte[], byte[]> consumer;
    private KafkaProducer<byte[], byte[]> producer;

    public Replayer(String bootstrapServers, String topic) {
        this.bootstrapServers = bootstrapServers;
        this.topic = topic;
        open();
    }

    private void open() {
        this.consumer = new KafkaConsumer<>(
                Map.<String, Object>of(
                        "bootstrap.servers", bootstrapServers,
                        "enable.auto.commit", false,
                        "default.api.timeout.ms", 15_000),
                new ByteArrayDeserializer(), new ByteArrayDeserializer());
        this.producer = new KafkaProducer<>(
                Map.<String, Object>of(
                        "bootstrap.servers", bootstrapServers,
                        "enable.idempotence", true,
                        "acks", "all",
                        "request.timeout.ms", 5_000,
                        "delivery.timeout.ms", 15_000,
                        "max.block.ms", 15_000),
                new ByteArraySerializer(), new ByteArraySerializer());
    }

    /** Re-produces count sampled, already-published records, each twice in a row. */
    public synchronized BurstResult duplicateBurst(long seed, int count) {
        return onClients(() -> duplicate(seed, count));
    }

    private BurstResult duplicate(long seed, int count) {
        List<ConsumerRecord<byte[], byte[]>> sample = sample(new SplittableRandom(seed), count);
        List<ConsumerRecord<byte[], byte[]>> twice = new ArrayList<>(sample.size() * 2);
        for (ConsumerRecord<byte[], byte[]> record : sample) {
            twice.add(record);
            twice.add(record);
        }
        produce(twice);
        return new BurstResult(sample.size(), twice.size(), eventIds(sample));
    }

    /** Re-produces count sampled records in a seeded shuffled order. */
    public synchronized BurstResult reorderBurst(long seed, int count) {
        return onClients(() -> reorder(seed, count));
    }

    private BurstResult reorder(long seed, int count) {
        SplittableRandom random = new SplittableRandom(seed);
        List<ConsumerRecord<byte[], byte[]>> sample = new ArrayList<>(sample(random, count));
        for (int i = sample.size() - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            ConsumerRecord<byte[], byte[]> swapped = sample.get(i);
            sample.set(i, sample.get(j));
            sample.set(j, swapped);
        }
        produce(sample);
        return new BurstResult(sample.size(), sample.size(), eventIds(sample));
    }

    @Override
    public synchronized void close() {
        close(Duration.ofSeconds(15));
    }

    private BurstResult onClients(Supplier<BurstResult> burst) {
        if (consumer == null) {
            open();
        }
        try {
            return burst.get();
        } catch (RuntimeException | Error e) {
            try {
                close(Duration.ZERO);
            } catch (RuntimeException | Error closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    private void close(Duration timeout) {
        if (consumer == null) {
            return;
        }
        try {
            producer.close(timeout);
        } finally {
            consumer.close(CloseOptions.timeout(timeout));
            consumer = null;
            producer = null;
        }
    }

    /** Where a record sits: its partition and offset. */
    private record Position(int partition, long offset) {}

    /** Up to count records published before this call, chosen by position so that a seed repeats. */
    private List<ConsumerRecord<byte[], byte[]>> sample(SplittableRandom random, int count) {
        if (count < 1) {
            throw new IllegalArgumentException("count must be at least 1");
        }
        List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                .map(p -> new TopicPartition(topic, p.partition()))
                .sorted(Comparator.comparingInt(TopicPartition::partition))
                .toList();
        consumer.assign(partitions);
        Map<TopicPartition, Long> starts = consumer.beginningOffsets(partitions);
        Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
        Set<Position> chosen = choose(random, count, partitions, starts, ends);
        consumer.seekToBeginning(partitions);
        return read(partitions, ends, chosen);
    }

    private static Set<Position> choose(SplittableRandom random, int count, List<TopicPartition> partitions,
            Map<TopicPartition, Long> starts, Map<TopicPartition, Long> ends) {
        long total = partitions.stream().mapToLong(p -> ends.get(p) - starts.get(p)).sum();
        long wanted = Math.min(count, total);
        Set<Long> indexes = new HashSet<>();
        while (indexes.size() < wanted) {
            indexes.add(random.nextLong(total));
        }
        Set<Position> chosen = new HashSet<>();
        for (long index : indexes) {
            long rest = index;
            for (TopicPartition p : partitions) {
                long size = ends.get(p) - starts.get(p);
                if (rest < size) {
                    chosen.add(new Position(p.partition(), starts.get(p) + rest));
                    break;
                }
                rest -= size;
            }
        }
        return chosen;
    }

    /** Reads up to the end offsets and returns the chosen records in partition and offset order. */
    private List<ConsumerRecord<byte[], byte[]>> read(
            List<TopicPartition> partitions, Map<TopicPartition, Long> ends, Set<Position> chosen) {
        List<ConsumerRecord<byte[], byte[]>> found = new ArrayList<>();
        long deadline = System.nanoTime() + READ_LIMIT.toNanos();
        while (found.size() < chosen.size() && partitions.stream().anyMatch(p -> consumer.position(p) < ends.get(p))) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("could not read " + topic + " within " + READ_LIMIT);
            }
            for (ConsumerRecord<byte[], byte[]> record : consumer.poll(Duration.ofMillis(200))) {
                if (chosen.contains(new Position(record.partition(), record.offset()))) {
                    found.add(record);
                }
            }
        }
        found.sort(Comparator.<ConsumerRecord<byte[], byte[]>>comparingInt(ConsumerRecord::partition)
                .thenComparingLong(ConsumerRecord::offset));
        return found;
    }

    /** No partition is named, so the default partitioner sends each keyed record back where it was. */
    private void produce(List<ConsumerRecord<byte[], byte[]>> records) {
        List<Future<?>> sends = new ArrayList<>(records.size());
        for (ConsumerRecord<byte[], byte[]> record : records) {
            sends.add(producer.send(new ProducerRecord<>(
                    topic, null, record.key(), record.value(), record.headers())));
        }
        producer.flush();
        for (Future<?> send : sends) {
            try {
                send.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while re-producing to " + topic, e);
            } catch (ExecutionException e) {
                throw new IllegalStateException("could not re-produce to " + topic, e.getCause());
            }
        }
    }

    private static List<UUID> eventIds(List<ConsumerRecord<byte[], byte[]>> records) {
        List<UUID> ids = new ArrayList<>(records.size());
        for (ConsumerRecord<byte[], byte[]> record : records) {
            Header header = record.headers().lastHeader("event-id");
            if (header != null) {
                ids.add(UUID.fromString(new String(header.value(), StandardCharsets.UTF_8)));
            }
        }
        return ids;
    }
}
