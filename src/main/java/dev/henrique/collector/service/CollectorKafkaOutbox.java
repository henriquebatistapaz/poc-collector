package dev.henrique.collector.service;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class CollectorKafkaOutbox implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(CollectorKafkaOutbox.class.getName());
    private final CollectorStateStore store;
    private final String topic;
    private final KafkaProducer<String, String> producer;
    private final java.util.concurrent.ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

    public CollectorKafkaOutbox(CollectorStateStore store, String bootstrapServers, String topic) {
        this.store = store;
        this.topic = topic;
        producer = new KafkaProducer<>(Map.of(
                "bootstrap.servers", bootstrapServers, "acks", "all", "enable.idempotence", true,
                "max.block.ms", 10000, "request.timeout.ms", 5000, "delivery.timeout.ms", 15000),
                new StringSerializer(), new StringSerializer());
    }

    public void start() {
        executor.scheduleWithFixedDelay(this::publish, 0, 2, TimeUnit.SECONDS);
    }

    private void publish() {
        try {
            for (var event : store.pendingEvents()) {
                producer.send(new ProducerRecord<>(topic, event.key(), event.envelope())).get(20, TimeUnit.SECONDS);
                store.markPublished(event);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOG.log(System.Logger.Level.WARNING, "Kafka publication remains pending", failure);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        producer.close(Duration.ofSeconds(5));
    }
}
