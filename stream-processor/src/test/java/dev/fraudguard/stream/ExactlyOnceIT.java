package dev.fraudguard.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.CustomerProfile;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import io.lettuce.core.RedisClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.streams.KafkaStreams;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Critério: exactly-once de ponta a ponta no stream. O processador cai no meio (close sem espera: a
 * transação em voo é abortada) e outro sobe com o estado local apagado (restaura do changelog). Ao
 * final, o perfil de cada cliente contou cada transação exatamente uma vez, e o Redis tem a mesma
 * versão.
 */
class ExactlyOnceIT {

  static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");
  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

  static {
    KAFKA.start();
    REDIS.start();
  }

  static final int EVENTS = 20_000, CUSTOMERS = 500;

  @Test
  void crashAndRestoreCountsEveryTransactionExactlyOnce() throws Exception {
    String redisUri = "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
    var props =
        new StreamProcessorApplication.Props(
            KAFKA.getBootstrapServers(),
            redisUri,
            "eos-it-" + UUID.randomUUID(),
            2,
            Files.createTempDirectory("eos-a").toString(),
            4,
            true);
    StreamProcessorApplication.createTopics(props);

    Map<String, Integer> count = new HashMap<>();
    Map<String, Double> sum = new HashMap<>();
    var rnd = new Random(7);
    try (var producer = producer()) {
      produce(producer, rnd, 0, EVENTS / 2, count, sum);

      // processo à parte, morto com SIGKILL no meio: sem commit final, sem fechar transação
      Process a =
          new ProcessBuilder(
                  ProcessHandle.current().info().command().orElse("java"),
                  "-cp",
                  System.getProperty("java.class.path"),
                  EosWorker.class.getName(),
                  props.bootstrapServers(),
                  props.applicationId(),
                  props.stateDir())
              .inheritIO()
              .start();
      awaitCommitted(props.applicationId(), EVENTS / 10);
      a.destroyForcibly().waitFor();

      produce(producer, rnd, EVENTS / 2, EVENTS, count, sum);
    }

    var restarted =
        new StreamProcessorApplication.Props(
            props.bootstrapServers(),
            redisUri,
            props.applicationId(),
            2,
            Files.createTempDirectory("eos-b").toString(),
            4,
            true);
    KafkaStreams b = start(restarted);
    var sink = new RedisSink(props.bootstrapServers(), redisUri, new SimpleMeterRegistry());
    sink.start();
    try {
      awaitCommitted(props.applicationId(), EVENTS);

      Map<String, CustomerProfile> latest = readProfiles();
      assertThat(latest).hasSize(count.size());
      for (var e : count.entrySet()) {
        CustomerProfile p = latest.get(e.getKey());
        assertThat(p.getN()).as(e.getKey()).isEqualTo(e.getValue().longValue());
        assertThat(p.getMean()).isCloseTo(sum.get(e.getKey()) / e.getValue(), within(1e-6));
      }

      // o sink materializa a mesma versão no Redis que o caminho síncrono lê
      var redis = RedisClient.create(redisUri).connect().sync();
      long deadline = System.currentTimeMillis() + 30_000;
      for (var e : count.entrySet()) {
        String n;
        while (!String.valueOf(e.getValue())
                .equals(n = redis.hget("{u:" + e.getKey() + "}:prof", "n"))
            && System.currentTimeMillis() < deadline) Thread.sleep(100);
        assertThat(n).as("redis " + e.getKey()).isEqualTo(String.valueOf(e.getValue()));
      }
    } finally {
      sink.stop();
      b.close(Duration.ofSeconds(10));
    }
  }

  static KafkaStreams start(StreamProcessorApplication.Props p) {
    var s =
        new KafkaStreams(
            FraudTopology.build(FraudTopology.Config.defaults()),
            StreamProcessorApplication.streamsConfig(p));
    s.start();
    return s;
  }

  static KafkaProducer<String, byte[]> producer() {
    return new KafkaProducer<>(
        Map.of(
            ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
            KAFKA.getBootstrapServers(),
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
            true,
            ProducerConfig.ACKS_CONFIG,
            "all"),
        new StringSerializer(),
        new ByteArraySerializer());
  }

  static void produce(
      KafkaProducer<String, byte[]> p,
      Random rnd,
      int from,
      int to,
      Map<String, Integer> count,
      Map<String, Double> sum)
      throws Exception {
    long t0 = 1_794_000_000_000L;
    for (int i = from; i < to; i++) {
      String customer = "cust-" + rnd.nextInt(CUSTOMERS);
      long cents = 100 + rnd.nextInt(100_000);
      var tx =
          Transaction.newBuilder()
              .setTxId("tx-" + i)
              .setCardId("card-" + customer)
              .setCustomerId(customer)
              .setAmountMinor(cents)
              .setEventTimeMs(t0 + i * 1000L)
              .setDeviceId("dev-" + rnd.nextInt(3))
              .setChannel(Channel.ECOMMERCE)
              .build();
      count.merge(customer, 1, Integer::sum);
      sum.merge(customer, cents / 100.0, Double::sum);
      p.send(
          new ProducerRecord<>(
              FraudTopology.TRANSACTIONS,
              null,
              tx.getEventTimeMs(),
              tx.getCardId(),
              TransactionEvent.newBuilder().setTx(tx).build().toByteArray()));
    }
    p.flush();
  }

  /**
   * Espera o grupo do Streams confirmar {@code atLeast} offsets em transactions <b>e</b> zerar o
   * atraso em todos os tópicos que ele lê, inclusive o de repartição por cliente (o perfil é
   * calculado nesse segundo sub-tópico).
   */
  static void awaitCommitted(String group, long atLeast) throws Exception {
    try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
      long deadline = System.currentTimeMillis() + 120_000;
      while (System.currentTimeMillis() < deadline) {
        var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
        long source =
            committed.entrySet().stream()
                .filter(
                    e ->
                        e.getKey().topic().equals(FraudTopology.TRANSACTIONS)
                            && e.getValue() != null)
                .mapToLong(e -> e.getValue().offset())
                .sum();
        boolean repartitionDone = true;
        if (atLeast >= EVENTS) {
          var repart =
              committed.keySet().stream()
                  .filter(tp -> tp.topic().endsWith("-repartition"))
                  .toList();
          var ends =
              admin
                  .listOffsets(
                      repart.stream()
                          .collect(
                              java.util.stream.Collectors.toMap(
                                  tp -> tp, tp -> OffsetSpec.latest())))
                  .all()
                  .get();
          repartitionDone =
              !repart.isEmpty()
                  && repart.stream()
                      .allMatch(tp -> committed.get(tp).offset() >= ends.get(tp).offset());
        }
        if (source >= atLeast && repartitionDone) return;
        Thread.sleep(200);
      }
      throw new AssertionError("streams não confirmou " + atLeast + " offsets a tempo");
    }
  }

  static Map<String, CustomerProfile> readProfiles() throws Exception {
    Map<String, CustomerProfile> latest = new HashMap<>();
    try (var c =
        new KafkaConsumer<>(
            Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.ISOLATION_LEVEL_CONFIG,
                "read_committed",
                ConsumerConfig.GROUP_ID_CONFIG,
                "it-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest"),
            new StringDeserializer(),
            new ByteArrayDeserializer())) {
      List<TopicPartition> parts =
          c.partitionsFor(FraudTopology.PROFILES).stream()
              .map(pi -> new TopicPartition(pi.topic(), pi.partition()))
              .toList();
      c.assign(parts);
      Map<TopicPartition, Long> end = c.endOffsets(parts);
      while (parts.stream().anyMatch(tp -> c.position(tp) < end.get(tp))) {
        for (var r : c.poll(Duration.ofMillis(500)))
          latest.put(r.key(), CustomerProfile.parseFrom(r.value()));
      }
    }
    return latest;
  }
}
