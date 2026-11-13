package dev.fraudguard.decision;

import dev.fraudguard.rules.RuleCompiler;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Hot reload de regras (design.md §5). O tópico compactado {@code rule-set-changes} guarda o último
 * snapshot de cada papel (chave {@code active} ou {@code shadow}; tombstone = shadow desligado).
 * Cada instância lê o tópico desde o início, sem grupo de consumidores: uma instância nova começa
 * já com o rule set ativo, sem consultar o banco.
 *
 * <p>Um snapshot que não compila é registrado e ignorado: a instância continua com o anterior.
 */
@Component
public class RuleSetChannel implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(RuleSetChannel.class);
  static final String TOPIC = "rule-set-changes";
  static final String ACTIVE = "active", SHADOW = "shadow";

  private final FraudGuardProperties.Kafka kafka;
  private final DecisionEngine engine;
  private final CountDownLatch caughtUp = new CountDownLatch(1);
  private volatile boolean running;
  private volatile KafkaConsumer<String, String> consumer;
  private volatile KafkaProducer<String, String> producer;
  private Thread thread;

  public RuleSetChannel(FraudGuardProperties props, DecisionEngine engine) {
    this.kafka = props.kafka();
    this.engine = engine;
  }

  @Override
  public void start() {
    running = true;
    if (!kafka.enabled()) return;
    thread = Thread.ofPlatform().daemon().name("rule-set-changes").start(this::loop);
    try {
      // não segura o boot para sempre: sem Kafka, segue com o rule set inicial e aplica depois
      if (!caughtUp.await(10, TimeUnit.SECONDS))
        log.warn("rule-set-changes não lido em 10 s; seguindo com o rule set atual");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void loop() {
    while (running) {
      try (var c =
          new KafkaConsumer<>(
              Map.<String, Object>of(
                  ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                  kafka.bootstrapServers(),
                  ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                  false),
              new StringDeserializer(),
              new StringDeserializer())) {
        consumer = c;
        ensureTopic();
        var tp = new TopicPartition(TOPIC, 0);
        c.assign(List.of(tp));
        c.seekToBeginning(List.of(tp));
        long end = c.endOffsets(List.of(tp)).get(tp);
        if (end == 0) caughtUp.countDown();
        while (running) {
          for (var r : c.poll(Duration.ofMillis(500))) {
            apply(r.key(), r.value());
            if (r.offset() + 1 >= end) caughtUp.countDown();
          }
        }
      } catch (WakeupException e) {
        return;
      } catch (Exception e) {
        log.warn("rule-set-changes indisponível ({}); nova tentativa em 2 s", e.toString());
        sleep(2000);
      }
    }
  }

  void apply(String key, String snapshot) {
    try {
      if (ACTIVE.equals(key) && snapshot != null) engine.activate(RuleCompiler.compile(snapshot));
      else if (SHADOW.equals(key))
        engine.shadow(snapshot == null ? null : RuleCompiler.compile(snapshot));
    } catch (RuntimeException e) {
      log.error("snapshot {} inválido; mantendo o anterior", key, e);
    }
  }

  /** Publica e espera a confirmação do broker (acks=all): a API só responde 200 depois disso. */
  void publish(String key, String snapshot) {
    if (!kafka.enabled()) throw new IllegalStateException("kafka desabilitado");
    try {
      producer().send(new ProducerRecord<>(TOPIC, 0, key, snapshot)).get(5, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("falha ao publicar em " + TOPIC + ": " + e.getMessage(), e);
    }
  }

  private synchronized KafkaProducer<String, String> producer() {
    if (producer == null) {
      producer =
          new KafkaProducer<>(
              Map.of(
                  ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                  kafka.bootstrapServers(),
                  ProducerConfig.ACKS_CONFIG,
                  "all",
                  ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                  true,
                  ProducerConfig.MAX_BLOCK_MS_CONFIG,
                  5000),
              new StringSerializer(),
              new StringSerializer());
    }
    return producer;
  }

  private void ensureTopic() throws Exception {
    try (Admin admin = Admin.create(Map.of("bootstrap.servers", kafka.bootstrapServers()))) {
      admin
          .createTopics(
              List.of(
                  new NewTopic(TOPIC, 1, (short) 1)
                      .configs(
                          Map.of(
                              TopicConfig.CLEANUP_POLICY_CONFIG,
                              TopicConfig.CLEANUP_POLICY_COMPACT))))
          .all()
          .get(10, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      if (!(e.getCause() instanceof TopicExistsException)) throw e;
    }
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void stop() {
    running = false;
    var c = consumer;
    if (c != null) c.wakeup();
    if (producer != null) producer.close(Duration.ofSeconds(2));
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  /** Antes dos servidores gRPC/HTTP: a primeira requisição já vê o rule set ativo. */
  @Override
  public int getPhase() {
    return -1;
  }
}
