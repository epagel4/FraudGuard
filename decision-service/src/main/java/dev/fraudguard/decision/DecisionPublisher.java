package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.Executors;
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
 * <p>shortcut: evento que falha no envio é perdido e contado; o spool local em disco (Q4) entra na
 * Fase 10.
 */
@Component
public class DecisionPublisher implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(DecisionPublisher.class);
  static final String TOPIC = "transactions";

  private final KafkaProducer<String, byte[]> producer;
  private final Counter sent, failed;

  public DecisionPublisher(FraudGuardProperties props, MeterRegistry registry) {
    var k = props.kafka();
    this.sent = Counter.builder("fraudguard.kafka.publish").tag("result", "ok").register(registry);
    this.failed =
        Counter.builder("fraudguard.kafka.publish").tag("result", "error").register(registry);
    if (!k.enabled()) {
      producer = null;
      return;
    }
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
                0),
            new StringSerializer(),
            new ByteArraySerializer());
    // busca os metadados fora do caminho quente: com max.block.ms=0, o primeiro send falharia
    Executors.newVirtualThreadPerTaskExecutor()
        .execute(
            () -> {
              try {
                producer.partitionsFor(TOPIC);
              } catch (RuntimeException e) {
                log.warn("kafka sem metadados ainda: {}", e.getMessage());
              }
            });
  }

  /**
   * @param shadow decisão do rule set shadow, ou null
   */
  void publish(Transaction tx, Decision d, Decision shadow) {
    if (producer == null) return;
    var event = TransactionEvent.newBuilder().setTx(tx).setDecision(d);
    if (shadow != null) event.setShadow(shadow);
    byte[] value = event.build().toByteArray();
    try {
      producer.send(
          new ProducerRecord<>(TOPIC, null, tx.getEventTimeMs(), tx.getCardId(), value),
          (md, e) -> (e == null ? sent : failed).increment());
    } catch (RuntimeException e) {
      failed.increment();
    }
  }

  @Override
  public void destroy() {
    if (producer != null) producer.close(java.time.Duration.ofSeconds(5));
  }
}
