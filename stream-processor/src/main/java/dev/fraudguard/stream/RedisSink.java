package dev.fraudguard.stream;

import dev.fraudguard.proto.v1.CustomerProfile;
import dev.fraudguard.proto.v1.FraudAlert;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.io.ClassPathResource;

/**
 * Leva o que o stream produz para o Redis que o caminho síncrono lê: perfis (versionados) e alertas
 * (flag "cartão sob revisão" com TTL).
 *
 * <p>Consumidor à parte, com {@code read_committed}: só vê saídas de transações Kafka confirmadas.
 * O offset só é confirmado depois que o Redis respondeu ao lote inteiro. Se cair no meio, o lote é
 * reprocessado, e as escritas são idempotentes (versão no perfil; SET na flag).
 */
public class RedisSink implements SmartLifecycle {

  private static final Logger log = LoggerFactory.getLogger(RedisSink.class);
  static final long PROFILE_TTL_MS = Duration.ofDays(90).toMillis();
  static final long FLAG_TTL_S = Duration.ofHours(24).toSeconds();

  private final Map<String, Object> consumerProps;
  private final String redisUri;
  private final Counter profilesWritten, profilesStale, flagsWritten;
  private volatile boolean running;
  private volatile KafkaConsumer<String, byte[]> consumer;
  private Thread thread;

  public RedisSink(String bootstrap, String redisUri, MeterRegistry registry) {
    this.redisUri = redisUri;
    this.consumerProps =
        Map.of(
            ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
            bootstrap,
            ConsumerConfig.GROUP_ID_CONFIG,
            "fraudguard-redis-sink",
            ConsumerConfig.ISOLATION_LEVEL_CONFIG,
            "read_committed",
            ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
            false,
            ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
            "earliest",
            ConsumerConfig.MAX_POLL_RECORDS_CONFIG,
            2000);
    this.profilesWritten =
        Counter.builder("fraudguard.sink")
            .tag("kind", "profile")
            .tag("result", "written")
            .register(registry);
    this.profilesStale =
        Counter.builder("fraudguard.sink")
            .tag("kind", "profile")
            .tag("result", "stale")
            .register(registry);
    this.flagsWritten =
        Counter.builder("fraudguard.sink")
            .tag("kind", "alert")
            .tag("result", "written")
            .register(registry);
  }

  @Override
  public void start() {
    running = true;
    thread = Thread.ofPlatform().name("redis-sink").start(this::loop);
  }

  private void loop() {
    while (running) {
      RedisClient client = RedisClient.create(redisUri);
      try (StatefulRedisConnection<String, String> conn = client.connect();
          var c =
              new KafkaConsumer<>(
                  consumerProps, new StringDeserializer(), new ByteArrayDeserializer())) {
        consumer = c;
        String sha = conn.sync().scriptLoad(script());
        c.subscribe(List.of(FraudTopology.PROFILES, FraudTopology.ALERTS));
        while (running) {
          var records = c.poll(Duration.ofMillis(500));
          if (records.isEmpty()) continue;
          writeBatch(conn, sha, records);
          c.commitSync();
        }
      } catch (WakeupException e) {
        // parada
      } catch (Exception e) {
        // reconecta e relê do último offset confirmado: escritas idempotentes tornam o replay
        // seguro
        log.warn("redis-sink falhou ({}); reiniciando em 1 s", e.toString());
        sleep();
      } finally {
        client.shutdown(Duration.ZERO, Duration.ofSeconds(1));
      }
    }
  }

  private void writeBatch(
      StatefulRedisConnection<String, String> conn,
      String sha,
      Iterable<ConsumerRecord<String, byte[]>> records)
      throws Exception {
    var r = conn.async();
    List<RedisFuture<?>> pending = new ArrayList<>();
    List<Boolean> isProfile = new ArrayList<>();
    for (var rec : records) {
      if (rec.value() == null) continue;
      if (rec.topic().equals(FraudTopology.PROFILES)) {
        CustomerProfile p = CustomerProfile.parseFrom(rec.value());
        String u = "{u:" + rec.key() + "}";
        var args = new ArrayList<String>(4 + p.getDevicesCount());
        args.add(Long.toString(p.getN()));
        args.add(Double.toString(p.getMean()));
        args.add(Double.toString(p.getM2()));
        args.add(Long.toString(PROFILE_TTL_MS));
        args.addAll(p.getDevicesList());
        pending.add(
            r.evalsha(
                sha,
                ScriptOutputType.INTEGER,
                new String[] {u + ":prof", u + ":dev"},
                args.toArray(String[]::new)));
        isProfile.add(true);
      } else {
        FraudAlert a = FraudAlert.parseFrom(rec.value());
        pending.add(
            r.set(
                "{c:" + a.getCardId() + "}:flag",
                a.getType().name(),
                SetArgs.Builder.ex(FLAG_TTL_S)));
        isProfile.add(false);
      }
    }
    for (int i = 0; i < pending.size(); i++) {
      Object res = pending.get(i).get(5, TimeUnit.SECONDS);
      if (!isProfile.get(i)) flagsWritten.increment();
      else if (Long.valueOf(1).equals(res)) profilesWritten.increment();
      else profilesStale.increment();
    }
  }

  private static String script() throws java.io.IOException {
    try (var in = new ClassPathResource("redis/profile_write.lua").getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void sleep() {
    try {
      Thread.sleep(1000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void stop() {
    running = false;
    var c = consumer;
    if (c != null) c.wakeup();
    try {
      if (thread != null) thread.join(5000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }
}
