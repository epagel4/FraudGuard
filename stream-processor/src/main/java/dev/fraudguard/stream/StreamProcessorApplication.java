package dev.fraudguard.stream;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.kafka.KafkaStreamsMetrics;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsConfig;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@EnableConfigurationProperties(StreamProcessorApplication.Props.class)
public class StreamProcessorApplication {

  public static void main(String[] args) {
    SpringApplication.run(StreamProcessorApplication.class, args);
  }

  /**
   * @param applicationId grupo/estado do Streams; trocar = reprocessar do início (usado no
   *     benchmark)
   * @param threads uma por núcleo disponível; o paralelismo máximo é o número de partições (12)
   */
  @ConfigurationProperties("fraudguard.stream")
  public record Props(
      @DefaultValue("localhost:9092") String bootstrapServers,
      @DefaultValue("redis://localhost:6379") String redisUri,
      @DefaultValue("fraudguard-stream") String applicationId,
      @DefaultValue("4") int threads,
      @DefaultValue("/tmp/fraudguard-streams") String stateDir,
      @DefaultValue("12") int partitions,
      @DefaultValue("true") boolean redisSink) {}

  static Properties streamsConfig(Props p) {
    var c = new Properties();
    c.put(StreamsConfig.APPLICATION_ID_CONFIG, p.applicationId());
    c.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, p.bootstrapServers());
    c.put(StreamsConfig.PROCESSING_GUARANTEE_CONFIG, StreamsConfig.EXACTLY_ONCE_V2);
    c.put(StreamsConfig.NUM_STREAM_THREADS_CONFIG, p.threads());
    c.put(StreamsConfig.STATE_DIR_CONFIG, p.stateDir());
    // EOS: o intervalo de commit é o atraso de visibilidade para quem lê com read_committed
    c.put(StreamsConfig.COMMIT_INTERVAL_MS_CONFIG, 100);
    c.put(StreamsConfig.STATESTORE_CACHE_MAX_BYTES_CONFIG, 64L * 1024 * 1024);
    c.put(StreamsConfig.consumerPrefix("max.poll.records"), 2000);
    c.put(StreamsConfig.producerPrefix("compression.type"), "lz4");
    c.put(StreamsConfig.producerPrefix("linger.ms"), 10);
    return c;
  }

  /** Cria os tópicos do design.md §4 se não existirem (idempotente). */
  static void createTopics(Props p) throws Exception {
    try (Admin admin =
        Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, p.bootstrapServers()))) {
      long day = Duration.ofDays(1).toMillis();
      var topics =
          List.of(
              new NewTopic(FraudTopology.TRANSACTIONS, p.partitions(), (short) 1)
                  .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, Long.toString(7 * day))),
              new NewTopic(FraudTopology.ALERTS, p.partitions(), (short) 1)
                  .configs(Map.of(TopicConfig.RETENTION_MS_CONFIG, Long.toString(30 * day))),
              new NewTopic(FraudTopology.PROFILES, p.partitions(), (short) 1)
                  .configs(
                      Map.of(
                          TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT)),
              new NewTopic("rule-set-changes", 1, (short) 1)
                  .configs(
                      Map.of(
                          TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT)));
      for (var t : topics) {
        try {
          admin.createTopics(List.of(t)).all().get();
        } catch (java.util.concurrent.ExecutionException e) {
          if (!(e.getCause() instanceof TopicExistsException)) throw e;
        }
      }
    }
  }

  @Bean
  SmartLifecycle streams(Props p, MeterRegistry registry) throws Exception {
    createTopics(p);
    var streams =
        new KafkaStreams(FraudTopology.build(FraudTopology.Config.defaults()), streamsConfig(p));
    new KafkaStreamsMetrics(streams).bindTo(registry);
    return new SmartLifecycle() {
      @Override
      public void start() {
        streams.start();
      }

      @Override
      public void stop() {
        streams.close(Duration.ofSeconds(10));
      }

      @Override
      public boolean isRunning() {
        return streams.state().isRunningOrRebalancing();
      }
    };
  }

  @Bean
  SmartLifecycle redisSink(Props p, MeterRegistry registry) {
    if (!p.redisSink()) {
      return new SmartLifecycle() {
        public void start() {}

        public void stop() {}

        public boolean isRunning() {
          return false;
        }
      };
    }
    return new RedisSink(p.bootstrapServers(), p.redisUri(), registry);
  }
}
