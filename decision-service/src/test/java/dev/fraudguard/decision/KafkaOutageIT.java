package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Q4: Kafka fora no caminho síncrono. As decisões seguem (rápidas, sem erro), os eventos vão para o
 * spool em disco e, quando o Kafka volta, chegam todos ao tópico com o event time original.
 */
@SpringBootTest(properties = {"fraudguard.grpc-port=0", "fraudguard.kafka.delivery-timeout=3s"})
class KafkaOutageIT extends RedisTestSupport {

  static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

  static {
    KAFKA.start();
  }

  @DynamicPropertySource
  static void kafka(DynamicPropertyRegistry r) {
    r.add("fraudguard.kafka.enabled", () -> "true");
    r.add("fraudguard.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    r.add(
        "fraudguard.kafka.spool-dir",
        () -> System.getProperty("java.io.tmpdir") + "/fg-spool-" + UUID.randomUUID());
  }

  @Autowired DecisionEngine engine;
  @Autowired RedisFeatureSource state;
  @Autowired MeterRegistry registry;

  double spool(String result) {
    var c = registry.find("fraudguard.spool").tag("result", result).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  void decisionsContinueAndEventsArriveAfterRecovery() throws Exception {
    awaitConnected(state);
    long eventTime = System.currentTimeMillis() - 60_000;
    // aquece: metadados do tópico no producer
    engine.evaluate(tx("warm", eventTime), System.nanoTime() + 1_000_000_000L);
    Thread.sleep(500);

    var docker = KAFKA.getDockerClient();
    docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
    Map<String, Long> sent = new HashMap<>();
    try {
      for (int i = 0; i < 50; i++) {
        String id = "out-" + i + "-" + UUID.randomUUID();
        long t0 = System.nanoTime();
        engine.evaluate(tx(id, eventTime + i), t0 + 1_000_000_000L);
        // a decisão não espera o Kafka
        assertThat((System.nanoTime() - t0) / 1e6).as("ms").isLessThan(50);
        sent.put(id, eventTime + i);
      }
      // depois do prazo de entrega (3 s), os eventos vão para o disco
      for (int i = 0; i < 100 && spool("spooled") < 50; i++) Thread.sleep(100);
      assertThat(spool("spooled")).isGreaterThanOrEqualTo(50);
    } finally {
      docker.unpauseContainerCmd(KAFKA.getContainerId()).exec();
    }

    // Kafka de volta: o spool é drenado e todos chegam, com o event time original
    for (int i = 0; i < 300 && spool("replayed") < 50; i++) Thread.sleep(100);
    assertThat(spool("replayed")).isGreaterThanOrEqualTo(50);
    assertThat(spool("dropped")).isZero();
    Map<String, Long> got = readEvents(sent.keySet());
    assertThat(got).containsAllEntriesOf(sent);
  }

  static Transaction tx(String id, long at) {
    return Transaction.newBuilder()
        .setTxId(id)
        .setCardId("card-" + id)
        .setAmountMinor(1000)
        .setEventTimeMs(at)
        .setChannel(Channel.ECOMMERCE)
        .build();
  }

  static Map<String, Long> readEvents(java.util.Set<String> ids) throws Exception {
    Map<String, Long> got = new HashMap<>();
    try (var c =
        new KafkaConsumer<>(
            Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG,
                "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest"),
            new StringDeserializer(),
            new ByteArrayDeserializer())) {
      c.subscribe(List.of(DecisionPublisher.TOPIC));
      long deadline = System.currentTimeMillis() + 30_000;
      while (got.size() < ids.size() && System.currentTimeMillis() < deadline) {
        for (var r : c.poll(Duration.ofMillis(500))) {
          String id = TransactionEvent.parseFrom(r.value()).getTx().getTxId();
          if (ids.contains(id)) got.put(id, r.timestamp());
        }
      }
    }
    return got;
  }
}
