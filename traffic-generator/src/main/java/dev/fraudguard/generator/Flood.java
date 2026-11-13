package dev.fraudguard.generator;

import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Pré-carga do tópico transactions para medir o throughput do stream separado do produtor. O event
 * time avança como num tráfego de 2.000 tx/s (as janelas de 10 min veem o volume real), não na
 * velocidade da escrita.
 */
final class Flood {

  static final long EVENT_TIME_STEP_US = 500; // 2.000 tx/s em event time

  static void run(String bootstrap, long events, int cards) throws Exception {
    run(
        bootstrap,
        events,
        cards,
        System.currentTimeMillis() - events * EVENT_TIME_STEP_US / 1000,
        EVENT_TIME_STEP_US);
  }

  /** Eventos em ordem de event time a partir de {@code t0}, um a cada {@code stepUs}. */
  static void run(String bootstrap, long events, int cards, long t0, long stepUs) throws Exception {
    var gen = new Synthetic(cards, 42);
    long start = System.nanoTime();
    try (var p =
        new KafkaProducer<>(
            Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                bootstrap,
                ProducerConfig.ACKS_CONFIG,
                "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                true,
                ProducerConfig.LINGER_MS_CONFIG,
                20,
                ProducerConfig.BATCH_SIZE_CONFIG,
                256 * 1024,
                ProducerConfig.COMPRESSION_TYPE_CONFIG,
                "lz4"),
            new StringSerializer(),
            new ByteArraySerializer())) {
      for (long i = 0; i < events; i++) {
        Transaction tx = gen.next(i, t0 + i * stepUs / 1000);
        p.send(
            new ProducerRecord<>(
                "transactions",
                null,
                tx.getEventTimeMs(),
                tx.getCardId(),
                TransactionEvent.newBuilder().setTx(tx).build().toByteArray()));
        if (i > 0 && i % 500_000 == 0) System.out.printf("  %,d enviados%n", i);
      }
      p.flush();
    }
    double s = (System.nanoTime() - start) / 1e9;
    System.out.printf(
        "flood: %,d eventos em %.1f s (%,.0f eventos/s no produtor)%n", events, s, events / s);
  }

  private Flood() {}
}
