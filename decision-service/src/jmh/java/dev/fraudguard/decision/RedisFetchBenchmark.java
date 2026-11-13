package dev.fraudguard.decision;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * Por que Lua (ADR-0002), medido: as mesmas features do cartão e do cliente buscadas de três
 * jeitos, contra um Redis real (docker compose up -d redis).
 *
 * <ul>
 *   <li>{@code sequential}: 10 comandos, um round-trip cada;
 *   <li>{@code pipelined}: os mesmos 10 comandos sem esperar entre eles (1 round-trip, mas não
 *       atômico: outra instância pode intercalar entre o ZADD e a leitura);
 *   <li>{@code luaPlusPipeline}: o que o serviço faz: script atômico do cartão + 3 leituras do
 *       cliente em paralelo.
 * </ul>
 */
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 10)
@Fork(1)
@State(Scope.Benchmark)
public class RedisFetchBenchmark {

  static final String[] CUSTOMER_FIELDS = {"n", "mean", "m2"};

  RedisClient client;
  StatefulRedisConnection<String, String> conn;
  RedisCommands<String, String> sync;
  RedisAsyncCommands<String, String> async;
  String sha;

  @Setup
  public void setup() throws Exception {
    client = RedisClient.create(System.getProperty("redis.uri", "redis://localhost:6379"));
    conn = client.connect();
    sync = conn.sync();
    async = conn.async();
    try (var in = RedisFetchBenchmark.class.getResourceAsStream("/redis/card_features.lua")) {
      sha = sync.scriptLoad(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    for (int i = 0; i < 1000; i++) {
      sync.hset("{u:" + i + "}:prof", Map.of("n", "20", "mean", "100", "m2", "11875"));
      sync.sadd("{u:" + i + "}:dev", "dev-a");
    }
  }

  @TearDown
  public void tearDown() {
    conn.close();
    client.shutdown();
  }

  /** Cliente pré-carregado (custo de leitura constante). */
  static int customer() {
    return ThreadLocalRandom.current().nextInt(1000);
  }

  /**
   * Cartões em espaço grande, como no tráfego real (e no k6): poucas transações por cartão na
   * janela. Com 1.000 cartões, cada ZSET chegava a 1.000 membros e o benchmark media o custo de
   * somar a janela no Lua, não o acesso.
   */
  static int card() {
    return ThreadLocalRandom.current().nextInt(10_000_000);
  }

  @Benchmark
  public Object sequential() {
    long now = System.currentTimeMillis();
    String c = "{c:" + card() + "}", u = "{u:" + customer() + "}";
    sync.zadd(c + ":vel", now, now + "|100.0");
    sync.zremrangebyscore(c + ":vel", io.lettuce.core.Range.create(0, now - 3_600_000));
    sync.pexpire(c + ":vel", 3_600_000);
    var w = sync.zrangebyscore(c + ":vel", io.lettuce.core.Range.create(now - 600_000, now));
    var loc = sync.hmget(c + ":loc", "lat", "lon", "ts");
    sync.hset(c + ":loc", Map.of("lat", "-23.5", "lon", "-46.6", "ts", Long.toString(now)));
    var flag = sync.exists(c + ":flag");
    var prof = sync.hmget(u + ":prof", CUSTOMER_FIELDS);
    var known = sync.sismember(u + ":dev", "dev-a");
    var n = sync.scard(u + ":dev");
    return new Object[] {w, loc, flag, prof, known, n};
  }

  @Benchmark
  public Object pipelined() throws Exception {
    long now = System.currentTimeMillis();
    String c = "{c:" + card() + "}", u = "{u:" + customer() + "}";
    RedisFuture<?>[] f = {
      async.zadd(c + ":vel", now, now + "|100.0"),
      async.zremrangebyscore(c + ":vel", io.lettuce.core.Range.create(0, now - 3_600_000)),
      async.pexpire(c + ":vel", 3_600_000),
      async.zrangebyscore(c + ":vel", io.lettuce.core.Range.create(now - 600_000, now)),
      async.hmget(c + ":loc", "lat", "lon", "ts"),
      async.hset(c + ":loc", Map.of("lat", "-23.5", "lon", "-46.6", "ts", Long.toString(now))),
      async.exists(c + ":flag"),
      async.hmget(u + ":prof", CUSTOMER_FIELDS),
      async.sismember(u + ":dev", "dev-a"),
      async.scard(u + ":dev")
    };
    for (RedisFuture<?> x : f) x.get();
    return f;
  }

  @Benchmark
  public Object luaPlusPipeline() throws Exception {
    long now = System.currentTimeMillis();
    String c = "{c:" + card() + "}", u = "{u:" + customer() + "}";
    RedisFuture<?>[] f = {
      async.evalsha(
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
          "600000"),
      async.hmget(u + ":prof", CUSTOMER_FIELDS),
      async.sismember(u + ":dev", "dev-a"),
      async.scard(u + ":dev")
    };
    for (RedisFuture<?> x : f) x.get();
    return f;
  }
}
