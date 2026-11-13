package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

/**
 * Publica transação + decisão no tópico {@code transactions} (chave = cartão) para o caminho
 * assíncrono. Fora do caminho de latência: {@code send} só enfileira, e com {@code max.block.ms=0}
 * nunca espera (sem metadados ou com o buffer cheio, falha na hora e conta a métrica).
 *
 * <p>Kafka fora (Q4): o evento que o producer recusa (buffer cheio) ou não consegue entregar
 * (timeout) vai para o {@link DiskSpool}, limitado; uma virtual thread reenvia quando o Kafka
 * volta. Spool cheio = evento descartado e contado. A decisão nunca espera nada disso.
 *
 * <p>Reenviado do spool, o evento chega fora de ordem: o stream usa event time, então ele conta se
 * cair dentro do grace da janela (1 min), e é descartado das janelas de velocidade se não; o perfil
 * (Welford) não depende de ordem. shortcut: num timeout ambíguo (o broker gravou, mas a resposta
 * não chegou), o reenvio duplica o evento; o producer idempotente não cobre reenvios entre sessões.
 */
@Component
public class DecisionPublisher implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(DecisionPublisher.class);
  static final String TOPIC = "transactions";

  private final KafkaProducer<String, byte[]> producer;
  private final Counter sent, failed, spooled, dropped, replayed;
  private final DiskSpool spool;

  public DecisionPublisher(FraudGuardProperties props, MeterRegistry registry) {
    var k = props.kafka();
    this.sent = Counter.builder("fraudguard.kafka.publish").tag("result", "ok").register(registry);
    this.failed =
        Counter.builder("fraudguard.kafka.publish").tag("result", "error").register(registry);
    this.spooled = Counter.builder("fraudguard.spool").tag("result", "spooled").register(registry);
    this.dropped = Counter.builder("fraudguard.spool").tag("result", "dropped").register(registry);
    this.replayed =
        Counter.builder("fraudguard.spool").tag("result", "replayed").register(registry);
    if (!k.enabled()) {
      producer = null;
      spool = null;
      return;
    }
    spool =
        new DiskSpool(java.nio.file.Path.of(k.spoolDir()), k.spoolMaxBytes(), 16L * 1024 * 1024);
    registry.gauge("fraudguard.spool.bytes", spool, DiskSpool::bytes);
    producer =
        new KafkaProducer<>(
            Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                k.bootstrapServers(),
                ProducerConfig.ACKS_CONFIG,
                "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                true,
                ProducerConfig.LINGER_MS_CONFIG,
                k.lingerMs(),
                ProducerConfig.COMPRESSION_TYPE_CONFIG,
                k.compression(),
                ProducerConfig.MAX_BLOCK_MS_CONFIG,
                0,
                // Kafka fora: desiste no prazo (20 s) e o evento vai para o spool (padrão seria 2
                // min)
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,
                (int) k.deliveryTimeout().toMillis() / 2,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,
                (int) k.deliveryTimeout().toMillis()),
            new StringSerializer(),
            new ByteArraySerializer());
    // metadados fora do caminho quente: com max.block.ms=0, partitionsFor só dispara a busca e
    // falha na hora; repete até o tópico aparecer (sem isso, os primeiros sends iriam para o spool)
    Thread.ofVirtual()
        .name("kafka-metadata")
        .start(
            () -> {
              for (int i = 0; i < 300; i++) {
                try {
                  if (!producer.partitionsFor(TOPIC).isEmpty()) return;
                } catch (RuntimeException e) {
                  if (i == 0) log.warn("kafka sem metadados ainda: {}", e.getMessage());
                }
                try {
                  Thread.sleep(100);
                } catch (InterruptedException ie) {
                  return;
                }
              }
            });
    Thread.ofVirtual().name("spool-drain").start(this::drainLoop);
  }

  private void drainLoop() {
    while (true) {
      try {
        Thread.sleep(1000);
        while (spool.drainOldest(this::resend) > 0) {}
      } catch (InterruptedException e) {
        return;
      } catch (Exception e) {
        // Kafka ainda fora: tenta de novo no próximo ciclo
      }
    }
  }

  /** Reenvia um segmento e só retorna se o broker confirmou todos (senão lança). */
  private void resend(List<DiskSpool.Entry> entries) {
    var futures = new ArrayList<java.util.concurrent.Future<?>>(entries.size());
    // event time preservado: o stream conta o evento na janela certa (se ainda dentro do grace)
    for (var e : entries)
      futures.add(
          producer.send(new ProducerRecord<>(TOPIC, null, e.timestampMs(), e.key(), e.value())));
    producer.flush();
    try {
      for (var f : futures) f.get(30, java.util.concurrent.TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("reenvio do spool falhou", e);
    }
    replayed.increment(entries.size());
  }

  private void toSpool(long timestampMs, String key, byte[] value) {
    (spool.append(timestampMs, key, value) ? spooled : dropped).increment();
  }

  /**
   * @param shadow decisão do rule set shadow, ou null
   */
  void publish(Transaction tx, Decision d, Decision shadow) {
    if (producer == null) return;
    var event = TransactionEvent.newBuilder().setTx(tx).setDecision(d);
    if (shadow != null) event.setShadow(shadow);
    byte[] value = event.build().toByteArray();
    String key = tx.getCardId();
    try {
      producer.send(
          new ProducerRecord<>(TOPIC, null, tx.getEventTimeMs(), key, value),
          (md, e) -> {
            if (e == null) {
              sent.increment();
            } else {
              failed.increment();
              toSpool(tx.getEventTimeMs(), key, value);
            }
          });
    } catch (RuntimeException e) {
      failed.increment();
      toSpool(tx.getEventTimeMs(), key, value);
    }
  }

  @Override
  public void destroy() {
    if (producer != null) producer.close(java.time.Duration.ofSeconds(5));
  }
}
