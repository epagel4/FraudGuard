package dev.fraudguard.decision;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.metrics.CommandLatencyRecorder;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * O acesso ao Redis como o RedisFeatureSource faz (script do cartão + 3 leituras do cliente),
 * variando o que o perfil da Fase 7 apontou: o coletor de latência por comando do Lettuce (ligado
 * por padrão) e a espera com {@code CompletableFuture.allOf} (que monta uma árvore de completions).
 * Rode com {@code -Pjmh.prof=gc}; requer Redis local.
 */
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 5)
@Measurement(iterations = 3, time = 10)
@Fork(1)
@State(Scope.Benchmark)
public class RedisWaitBenchmark {

  @Param({"on", "off"})
  String latencyMetrics;

  @Param({"allOf", "sequential"})
  String wait;

  ClientResources resources;
  RedisClient client;
  StatefulRedisConnection<String, String> conn;
  RedisAsyncCommands<String, String> async;
  String sha;

  @Setup
  public void setup() throws Exception {
    var b = DefaultClientResources.builder();
    if (latencyMetrics.equals("off")) b.commandLatencyRecorder(CommandLatencyRecorder.disabled());
    resources = b.build();
    client =
        RedisClient.create(
            resources, RedisURI.create(System.getProperty("redis.uri", "redis://localhost:6379")));
    conn = client.connect();
    async = conn.async();
    try (var in = getClass().getResourceAsStream("/redis/card_features.lua")) {
      sha = conn.sync().scriptLoad(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    for (int i = 0; i < 1000; i++) {
      conn.sync().hset("{u:" + i + "}:prof", Map.of("n", "20", "mean", "100", "m2", "11875"));
      conn.sync().sadd("{u:" + i + "}:dev", "dev-a");
    }
  }

  @TearDown
  public void tearDown() {
    conn.close();
    client.shutdown();
    resources.shutdown();
  }

  @Benchmark
  public Object fetch() throws Exception {
    var rnd = ThreadLocalRandom.current();
    long now = System.currentTimeMillis();
    String c = "{c:" + rnd.nextInt(10_000_000) + "}", u = "{u:" + rnd.nextInt(1000) + "}";
    CompletableFuture<?> card =
        async
            .evalsha(
                sha,
                ScriptOutputType.MULTI,
                new String[] {c + ":vel", c + ":loc", c + ":flag"},
                Long.toString(now),
                "tx-" + now,
                "100.0",
                "1",
                "-23.5",
                "-46.6",
                "3600000",
                "1",
                "600000")
            .toCompletableFuture();
    CompletableFuture<?> prof = async.hmget(u + ":prof", "n", "mean", "m2").toCompletableFuture();
    CompletableFuture<?> known = async.sismember(u + ":dev", "dev-a").toCompletableFuture();
    CompletableFuture<?> count = async.scard(u + ":dev").toCompletableFuture();
    long deadline = System.nanoTime() + 5_000_000_000L;
    if (wait.equals("allOf")) {
      CompletableFuture.allOf(card, prof, known, count).get(5, TimeUnit.SECONDS);
    } else {
      for (CompletableFuture<?> f : new CompletableFuture<?>[] {card, prof, known, count}) {
        f.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      }
    }
    return card;
  }
}
