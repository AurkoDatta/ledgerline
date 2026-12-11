package ledgerline.harness.replayer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;

class ReplayerIT {

    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    @BeforeAll
    static void start() {
        KAFKA.start();
    }

    @AfterAll
    static void stop() {
        KAFKA.stop();
    }

    /** Everything about a record that a re-produced copy must keep, in comparable form. */
    record Copy(int partition, String key, String value, List<String> headers) {

        static Copy of(ConsumerRecord<byte[], byte[]> r) {
            List<String> headers = new ArrayList<>();
            r.headers().forEach(h -> headers.add(h.key() + "=" + Arrays.toString(h.value())));
            return new Copy(r.partition(), Arrays.toString(r.key()), Arrays.toString(r.value()), headers);
        }
    }

    @Test
    void duplicateBurstProducesEachSampledRecordTwiceByteForByte() throws Exception {
        String topic = topicWith(ids(100));
        List<ConsumerRecord<byte[], byte[]>> originals = readAll(topic);

        BurstResult result;
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topic)) {
            result = replayer.duplicateBurst(7, 20);
        }

        assertThat(result.sampled()).isEqualTo(20);
        assertThat(result.produced()).isEqualTo(40);
        assertThat(result.eventIds()).hasSize(20).doesNotHaveDuplicates();
        List<ConsumerRecord<byte[], byte[]>> added = added(topic, originals);
        assertThat(added).hasSize(40);
        for (int partition = 0; partition < 3; partition++) {
            int p = partition;
            List<Copy> copies = added.stream().filter(r -> r.partition() == p).map(Copy::of).toList();
            for (int i = 0; i < copies.size(); i += 2) {
                assertThat(copies.get(i + 1)).isEqualTo(copies.get(i));
            }
            assertThat(originals.stream().map(Copy::of).toList()).containsAll(copies);
        }
        assertThat(added).extracting(ReplayerIT::eventId).containsOnly(result.eventIds().toArray(UUID[]::new));
    }

    @Test
    void twoBurstsAtOnceOnOneReplayerBothComplete() throws Exception {
        String topic = topicWith(ids(100));
        List<ConsumerRecord<byte[], byte[]>> originals = readAll(topic);
        CountDownLatch go = new CountDownLatch(1);

        BurstResult duplicate;
        BurstResult reorder;
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topic);
             ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<BurstResult> first = pool.submit(() -> {
                go.await();
                return replayer.duplicateBurst(11, 20);
            });
            Future<BurstResult> second = pool.submit(() -> {
                go.await();
                return replayer.reorderBurst(12, 30);
            });
            go.countDown();
            duplicate = first.get(60, TimeUnit.SECONDS);
            reorder = second.get(60, TimeUnit.SECONDS);
        }

        assertThat(duplicate.produced()).isEqualTo(40);
        assertThat(reorder.produced()).isEqualTo(30);
        assertThat(added(topic, originals)).hasSize(70);
    }

    @Test
    void reorderBurstProducesAPermutationOfTheSample() throws Exception {
        List<UUID> published = ids(100);
        String topic = topicWith(published);
        List<ConsumerRecord<byte[], byte[]>> originals = readAll(topic);

        BurstResult result;
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topic)) {
            result = replayer.reorderBurst(7, 30);
        }

        assertThat(result.sampled()).isEqualTo(30);
        assertThat(result.produced()).isEqualTo(30);
        assertThat(result.eventIds()).hasSize(30).doesNotHaveDuplicates();
        List<ConsumerRecord<byte[], byte[]>> added = added(topic, originals);
        assertThat(added).extracting(ReplayerIT::eventId)
                .containsExactlyInAnyOrderElementsOf(result.eventIds());
        assertThat(originals.stream().map(Copy::of).toList()).containsAll(added.stream().map(Copy::of).toList());
        List<UUID> originalOrder = originals.stream().map(ReplayerIT::eventId)
                .filter(result.eventIds()::contains).toList();
        assertThat(added.stream().map(ReplayerIT::eventId).toList()).isNotEqualTo(originalOrder);
    }

    @Test
    void sameSeedSamplesTheSameRecordsFromTheSameTopicContent() throws Exception {
        List<UUID> published = ids(60);
        String first = topicWith(published);
        String second = topicWith(published);
        try (Replayer a = new Replayer(KAFKA.getBootstrapServers(), first);
                Replayer b = new Replayer(KAFKA.getBootstrapServers(), second)) {
            assertThat(b.reorderBurst(11, 10).eventIds()).isEqualTo(a.reorderBurst(11, 10).eventIds());
        }
    }

    @Test
    void aTopicWithFewerRecordsThanCountGivesASmallerSample() throws Exception {
        String topic = topicWith(ids(5));
        String empty = topicWith(List.of());
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topic);
                Replayer nothing = new Replayer(KAFKA.getBootstrapServers(), empty)) {
            BurstResult result = replayer.duplicateBurst(1, 50);
            assertThat(result.sampled()).isEqualTo(5);
            assertThat(result.produced()).isEqualTo(10);
            assertThat(nothing.reorderBurst(1, 50)).isEqualTo(new BurstResult(0, 0, List.of()));
        }
    }

    @Test
    void usesNoConsumerGroup() throws Exception {
        String topic = topicWith(ids(10));
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topic)) {
            replayer.duplicateBurst(1, 5);
        }
        try (Admin admin = admin()) {
            assertThat(admin.listGroups().all().get(30, TimeUnit.SECONDS)).isEmpty();
        }
    }

    @Test
    void rejectsACountBelowOne() throws Exception {
        try (Replayer replayer = new Replayer(KAFKA.getBootstrapServers(), topicWith(ids(1)))) {
            assertThatThrownBy(() -> replayer.duplicateBurst(1, 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static List<UUID> ids(int n) {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(new UUID(1, i));
        }
        return ids;
    }

    private static Admin admin() {
        return Admin.create(Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()));
    }

    private static String topicWith(List<UUID> eventIds) throws Exception {
        String topic = "t-" + UUID.randomUUID();
        try (Admin admin = admin()) {
            admin.createTopics(List.of(new NewTopic(topic, 3, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
        try (var producer = new KafkaProducer<>(
                Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new ByteArraySerializer(), new ByteArraySerializer())) {
            for (UUID id : eventIds) {
                var record = new ProducerRecord<>(topic, bytes("transfer-" + id), bytes("{\"eventId\":\"" + id + "\"}"));
                record.headers().add(new RecordHeader("event-id", bytes(id.toString())));
                record.headers().add(new RecordHeader("event-type", bytes("TransferPosted")));
                producer.send(record).get(30, TimeUnit.SECONDS);
            }
        }
        return topic;
    }

    /** Records on the topic that were not there when {@code originals} was read. */
    private static List<ConsumerRecord<byte[], byte[]>> added(
            String topic, List<ConsumerRecord<byte[], byte[]>> originals) {
        return readAll(topic).stream()
                .filter(r -> originals.stream()
                        .noneMatch(o -> o.partition() == r.partition() && o.offset() == r.offset()))
                .toList();
    }

    private static List<ConsumerRecord<byte[], byte[]>> readAll(String topic) {
        try (var consumer = new KafkaConsumer<>(
                Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                    .map(p -> new TopicPartition(topic, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
            List<ConsumerRecord<byte[], byte[]>> records = new ArrayList<>();
            while (partitions.stream().anyMatch(p -> consumer.position(p) < ends.get(p))) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            return records;
        }
    }

    private static UUID eventId(ConsumerRecord<byte[], byte[]> r) {
        return UUID.fromString(new String(r.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
