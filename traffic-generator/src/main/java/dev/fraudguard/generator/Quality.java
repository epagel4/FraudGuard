package dev.fraudguard.generator;

import dev.fraudguard.proto.v1.AlertType;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.DecisionServiceGrpc;
import dev.fraudguard.proto.v1.FraudAlert;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * Qualidade das regras com a arquitetura inteira no caminho:
 *
 * <ol>
 *   <li>histórico legítimo (6 h) direto no Kafka: o stream monta os perfis e o sink grava no Redis;
 *   <li>2 horas de tráfego de avaliação rotulado pelo endpoint gRPC real (decisão síncrona com o
 *       estado do Redis);
 *   <li>alertas do stream sobre o mesmo tráfego (o decision-service publica cada decisão);
 *   <li>relatório: matriz de confusão, precisão e recall por regra e por cenário.
 * </ol>
 */
final class Quality {

  static void run(
      String bootstrap, String grpc, String streamGroup, int cards, int rate, Path report, Path raw)
      throws Exception {
    long now = System.currentTimeMillis();
    long historyEvents = cards * 15L; // ~30 por cliente (2 cartões cada): perfil com n ≥ 10
    // 6 h de event time antes da avaliação. Com 6 dias (primeira versão), o stream avançava dias em
    // segundos, a janela deslizante abria e descartava ~1.500 segmentos de RocksDB por task e as
    // transações passavam do timeout do EOS (fencing em ciclo). 6 h dão ~2,5 tx/h por cartão:
    // perfil
    // com n ≥ 10 sem rajadas de velocidade.
    long historyTo = now - Duration.ofHours(2).toMillis() - Duration.ofMinutes(5).toMillis();
    long historyFrom = historyTo - Duration.ofHours(6).toMillis();
    long historySpanUs = (historyTo - historyFrom) * 1000;
    System.out.printf("histórico: %,d transações legítimas → Kafka%n", historyEvents);
    Flood.run(bootstrap, historyEvents, cards, historyFrom, historySpanUs / historyEvents);
    LagMeter.awaitDrained(bootstrap, Duration.ofMinutes(15), streamGroup, "fraudguard-redis-sink");
    System.out.println("perfis materializados no Redis");

    long evalFrom = now - Duration.ofHours(2).toMillis(), evalTo = now - 60_000;
    List<Scenarios.Labeled> txs =
        new Scenarios(new Synthetic(cards, 7), evalFrom, evalTo).build(Scenarios.Mix.standard());
    System.out.printf("avaliação: %,d transações → gRPC a %,d req/s%n", txs.size(), rate);
    var decisions = send(grpc, txs, rate);

    LagMeter.awaitDrained(bootstrap, Duration.ofMinutes(5), streamGroup);
    Map<String, Set<AlertType>> alerts = readAlerts(bootstrap, evalFrom);
    Map<String, Decision> shadow = readShadow(bootstrap, evalFrom);
    Report.write(report, raw, txs, decisions, alerts, shadow, rate);
    System.out.println("relatório: " + report);
  }

  static AtomicReferenceArray<Decision> send(String target, List<Scenarios.Labeled> txs, int rate)
      throws InterruptedException {
    var channel = ManagedChannelBuilder.forTarget(target).usePlaintext().build();
    var stub = DecisionServiceGrpc.newStub(channel);
    var out = new AtomicReferenceArray<Decision>(txs.size());
    var inFlight = new Semaphore(256);
    var done = new CountDownLatch(txs.size());
    var errors = new AtomicInteger();
    long start = System.nanoTime();
    for (int i = 0; i < txs.size(); i++) {
      long due = start + (long) (i * 1e9 / rate);
      long wait = due - System.nanoTime();
      if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
      inFlight.acquire();
      int idx = i;
      stub.withDeadlineAfter(1, TimeUnit.SECONDS)
          .evaluate(
              txs.get(i).tx(),
              new StreamObserver<>() {
                public void onNext(Decision d) {
                  out.set(idx, d);
                }

                public void onError(Throwable t) {
                  errors.incrementAndGet();
                  inFlight.release();
                  done.countDown();
                }

                public void onCompleted() {
                  inFlight.release();
                  done.countDown();
                }
              });
    }
    done.await();
    channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
    if (errors.get() > 0) System.out.printf("  %,d chamadas com erro%n", errors.get());
    return out;
  }

  /**
   * Decisões do rule set em shadow, que o decision-service publica junto de cada transação (Fase
   * 9). Vazio se não há shadow ativo.
   */
  static Map<String, Decision> readShadow(String bootstrap, long sinceMs) {
    Map<String, Decision> byTx = new HashMap<>();
    try (var c =
        new KafkaConsumer<>(
            Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG,
                "quality-shadow-" + UUID.randomUUID()),
            new StringDeserializer(),
            new ByteArrayDeserializer())) {
      List<TopicPartition> parts =
          c.partitionsFor("transactions").stream()
              .map(p -> new TopicPartition(p.topic(), p.partition()))
              .toList();
      c.assign(parts);
      var since = new HashMap<TopicPartition, Long>();
      parts.forEach(p -> since.put(p, sinceMs));
      var offsets = c.offsetsForTimes(since);
      var end = c.endOffsets(parts);
      for (var p : parts) {
        var o = offsets.get(p);
        c.seek(p, o == null ? end.get(p) : o.offset());
      }
      while (parts.stream().anyMatch(p -> c.position(p) < end.get(p))) {
        for (var r : c.poll(Duration.ofMillis(500))) {
          try {
            var e = dev.fraudguard.proto.v1.TransactionEvent.parseFrom(r.value());
            if (e.hasShadow()) byTx.put(e.getTx().getTxId(), e.getShadow());
          } catch (com.google.protobuf.InvalidProtocolBufferException ex) {
            throw new IllegalStateException(ex);
          }
        }
      }
    }
    return byTx;
  }

  /** Alertas do stream cujo event time é a partir de {@code sinceMs} (o histórico fica de fora). */
  static Map<String, Set<AlertType>> readAlerts(String bootstrap, long sinceMs) {
    Map<String, Set<AlertType>> byCard = new HashMap<>();
    try (var c =
        new KafkaConsumer<>(
            Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG,
                "quality-" + UUID.randomUUID(),
                ConsumerConfig.ISOLATION_LEVEL_CONFIG,
                "read_committed"),
            new StringDeserializer(),
            new ByteArrayDeserializer())) {
      List<TopicPartition> parts =
          c.partitionsFor("fraud-alerts").stream()
              .map(p -> new TopicPartition(p.topic(), p.partition()))
              .toList();
      c.assign(parts);
      // o registro do alerta carrega o event time da transação que o disparou
      var since = new HashMap<TopicPartition, Long>();
      parts.forEach(p -> since.put(p, sinceMs));
      var offsets = c.offsetsForTimes(since);
      var end = c.endOffsets(parts);
      for (var p : parts) {
        var o = offsets.get(p);
        c.seek(p, o == null ? end.get(p) : o.offset());
      }
      while (parts.stream().anyMatch(p -> c.position(p) < end.get(p))) {
        for (var r : c.poll(Duration.ofMillis(500))) {
          try {
            FraudAlert a = FraudAlert.parseFrom(r.value());
            byCard
                .computeIfAbsent(a.getCardId(), k -> EnumSet.noneOf(AlertType.class))
                .add(a.getType());
          } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
          }
        }
      }
    }
    return byCard;
  }

  private Quality() {}
}
