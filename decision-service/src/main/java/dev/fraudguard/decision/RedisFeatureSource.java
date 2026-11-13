package dev.fraudguard.decision;

import com.github.benmanes.caffeine.cache.AsyncLoadingCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.rules.FeatureKey;
import dev.fraudguard.rules.FeatureVector;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * Estado do caminho síncrono (ADR-0002). Por decisão, em paralelo e numa única espera:
 *
 * <ul>
 *   <li>script Lua do cartão (slot {c:card}): atualiza a velocidade e a última posição e devolve as
 *       features, de forma atômica;
 *   <li>leituras do cliente (slot {u:customer}): HMGET do perfil + SISMEMBER/SCARD dos
 *       dispositivos, enviados em sequência na mesma conexão (pipeline implícito do Lettuce);
 *   <li>listas de bloqueio: Caffeine local, que só vai ao Redis no miss ou no refresh.
 * </ul>
 *
 * São slots diferentes num cluster, por isso dois comandos e não um script; o custo de parede
 * continua sendo uma ida e volta. Nada aqui espera mais que o orçamento: estourou, a decisão sai
 * sem estado (REVIEW mínimo) e o disjuntor conta a falha.
 */
@Component
public class RedisFeatureSource implements DisposableBean {

  private static final Logger log = LoggerFactory.getLogger(RedisFeatureSource.class);
  private static final int MIN_PROFILE_N = 10;

  private final RedisClient client;
  private final String script;
  private final ScheduledExecutorService connector =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("redis-connect").factory());
  private final CircuitBreaker breaker;
  private final long budgetNanos;
  private final AsyncLoadingCache<String, Boolean> blocklist;
  private final Counter ok, timeout, error, circuitOpen, noBudget, disconnected;

  private volatile RedisAsyncCommands<String, String> redis;
  private volatile String sha;

  public RedisFeatureSource(FraudGuardProperties props, MeterRegistry registry) {
    var r = props.redis();
    this.budgetNanos = r.timeout().toNanos();
    this.breaker =
        new CircuitBreaker(
            r.breakerFailureRate(),
            r.breakerMinCalls(),
            r.breakerWindow().toNanos(),
            r.breakerOpen().toNanos(),
            System::nanoTime);
    this.client = RedisClient.create(RedisURI.create(r.uri()));
    client.setOptions(
        ClientOptions.builder()
            // Redis fora: falha na hora em vez de enfileirar (nunca trava)
            .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .requestQueueSize(10_000)
            // comandos que já estouraram o orçamento não ficam pendurados na fila do Lettuce
            .timeoutOptions(TimeoutOptions.enabled(Duration.ofMillis(200)))
            .build());
    try (var in = new ClassPathResource("redis/card_features.lua").getInputStream()) {
      this.script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    this.blocklist =
        Caffeine.newBuilder()
            .maximumSize(r.blocklistCacheSize())
            .expireAfterWrite(r.blocklistTtl())
            .refreshAfterWrite(r.blocklistRefresh())
            .recordStats()
            .buildAsync(
                (key, executor) -> {
                  var c = redis;
                  if (c == null)
                    return CompletableFuture.failedFuture(new IllegalStateException("redis"));
                  return c.sismember(key.charAt(0) == 'd' ? "bl:device" : "bl:ip", key.substring(2))
                      .toCompletableFuture();
                });
    CaffeineCacheMetrics.monitor(registry, blocklist, "blocklist");
    this.ok = Counter.builder("fraudguard.redis").tag("result", "ok").register(registry);
    this.timeout = Counter.builder("fraudguard.redis").tag("result", "timeout").register(registry);
    this.error = Counter.builder("fraudguard.redis").tag("result", "error").register(registry);
    // sem chamar o Redis, por motivo: circuito aberto, prazo do cliente já gasto antes de chegar
    // aqui (fila), ou ainda sem conexão
    this.circuitOpen =
        Counter.builder("fraudguard.redis").tag("result", "circuit_open").register(registry);
    this.noBudget =
        Counter.builder("fraudguard.redis").tag("result", "no_budget").register(registry);
    this.disconnected =
        Counter.builder("fraudguard.redis").tag("result", "disconnected").register(registry);
    registry.gauge("fraudguard.redis.circuit", breaker, b -> b.state().ordinal());
    // o serviço sobe mesmo com o Redis fora; conecta em segundo plano
    connector.execute(this::connect);
  }

  private void connect() {
    try {
      StatefulRedisConnection<String, String> c = client.connect();
      sha = c.sync().scriptLoad(script);
      redis = c.async();
      log.info("redis conectado");
    } catch (RuntimeException e) {
      log.warn("redis indisponível ({}); nova tentativa em 1 s", e.getMessage());
      connector.schedule(this::connect, 1, TimeUnit.SECONDS);
    }
  }

  /**
   * Preenche as features de estado e as listas de bloqueio.
   *
   * @param deadlineNanos prazo absoluto ({@link System#nanoTime()}) do cliente
   * @return true se o estado veio completo (modo FULL); false = decidir sem estado
   */
  boolean fill(Transaction tx, FeaturePlan plan, FeatureVector v, long deadlineNanos) {
    long start = System.nanoTime();
    // 1 ms de reserva para avaliar e responder dentro do prazo do cliente
    long budget = Math.min(budgetNanos, deadlineNanos - start - 1_000_000);
    var c = redis;
    boolean callRedis = false;
    if (c == null) disconnected.increment();
    else if (budget <= 0) noBudget.increment();
    else if (!breaker.tryAcquire()) circuitOpen.increment();
    else callRedis = true;

    CompletableFuture<Boolean> dev = blocked("d:", tx.getDeviceId(), callRedis);
    CompletableFuture<Boolean> ip = blocked("i:", tx.getIp(), callRedis);
    if (!callRedis) {
      setBlocked(v, "device.blocked", dev);
      setBlocked(v, "ip.blocked", ip);
      return false;
    }

    CompletableFuture<List<Object>> card = cardScript(c, tx, plan);
    boolean customer = !tx.getCustomerId().isEmpty() && (plan.profile() || plan.device());
    String cust = "{u:" + tx.getCustomerId() + "}";
    CompletableFuture<List<io.lettuce.core.KeyValue<String, String>>> prof =
        customer && plan.profile()
            ? c.hmget(cust + ":prof", "n", "mean", "m2").toCompletableFuture()
            : CompletableFuture.completedFuture(null);
    boolean deviceKnowable = customer && plan.device() && !tx.getDeviceId().isEmpty();
    CompletableFuture<Boolean> known =
        deviceKnowable
            ? c.sismember(cust + ":dev", tx.getDeviceId()).toCompletableFuture()
            : CompletableFuture.completedFuture(null);
    CompletableFuture<Long> devCount =
        deviceKnowable
            ? c.scard(cust + ":dev").toCompletableFuture()
            : CompletableFuture.completedFuture(null);

    try {
      CompletableFuture.allOf(card, prof, known, devCount, dev, ip)
          .get(budget - (System.nanoTime() - start), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      breaker.onFailure();
      timeout.increment();
      setBlocked(v, "device.blocked", dev);
      setBlocked(v, "ip.blocked", ip);
      return false;
    } catch (Exception e) {
      if (e.getCause() instanceof RedisNoScriptException) reloadScript(c);
      breaker.onFailure();
      error.increment();
      setBlocked(v, "device.blocked", dev);
      setBlocked(v, "ip.blocked", ip);
      return false;
    }
    breaker.onSuccess();
    ok.increment();
    setBlocked(v, "device.blocked", dev);
    setBlocked(v, "ip.blocked", ip);
    applyCard(card.join(), plan, v);
    if (prof.join() != null) applyProfile(prof.join(), tx, v);
    if (known.join() != null && devCount.join() > 0) v.set("device.is_new", !known.join());
    return true;
  }

  private CompletableFuture<Boolean> blocked(String prefix, String id, boolean callRedis) {
    if (id.isEmpty()) return CompletableFuture.completedFuture(null);
    String key = prefix + id;
    if (callRedis) return blocklist.get(key);
    // sem Redis: só o que já está em cache local
    var cached = blocklist.getIfPresent(key);
    return cached == null ? CompletableFuture.completedFuture(null) : cached;
  }

  private static void setBlocked(FeatureVector v, String feature, CompletableFuture<Boolean> f) {
    // incompleto ou falhou = desconhecido (a regra não dispara)
    if (f.isDone() && !f.isCompletedExceptionally() && f.join() != null) v.set(feature, f.join());
  }

  private CompletableFuture<List<Object>> cardScript(
      RedisAsyncCommands<String, String> c, Transaction tx, FeaturePlan plan) {
    String card = "{c:" + tx.getCardId() + "}";
    long[] w = plan.windowsMs();
    boolean geo = tx.getChannel() != Channel.ECOMMERCE && (tx.getLat() != 0 || tx.getLon() != 0);
    String[] args = new String[8 + w.length];
    args[0] = Long.toString(tx.getEventTimeMs());
    args[1] = tx.getTxId();
    args[2] = Double.toString(tx.getAmountMinor() / 100.0);
    args[3] = geo ? "1" : "0";
    args[4] = Double.toString(tx.getLat());
    args[5] = Double.toString(tx.getLon());
    args[6] = Long.toString(plan.maxWindowMs());
    args[7] = Integer.toString(w.length);
    for (int i = 0; i < w.length; i++) args[8 + i] = Long.toString(w[i]);
    return c.<List<Object>>evalsha(
            sha,
            ScriptOutputType.MULTI,
            new String[] {card + ":vel", card + ":loc", card + ":flag"},
            args)
        .toCompletableFuture();
  }

  private void reloadScript(RedisAsyncCommands<String, String> c) {
    c.scriptLoad(script).thenAccept(s -> sha = s);
  }

  private static void applyCard(List<Object> r, FeaturePlan plan, FeatureVector v) {
    long[] w = plan.windowsMs();
    for (int i = 0; i < w.length; i++) {
      Duration d = Duration.ofMillis(w[i]);
      v.set(FeatureKey.of("card.count", d), Double.parseDouble((String) r.get(2 * i)));
      v.set(FeatureKey.of("card.amount_sum", d), Double.parseDouble((String) r.get(2 * i + 1)));
    }
    int g = 2 * w.length;
    setIfPresent(v, "card.km_from_last", (String) r.get(g));
    setIfPresent(v, "card.minutes_since_last", (String) r.get(g + 1));
    setIfPresent(v, "card.geo_speed_kmh", (String) r.get(g + 2));
    v.set("card.flagged", "1".equals(r.get(g + 3)));
  }

  private static void setIfPresent(FeatureVector v, String feature, String value) {
    if (value != null && !value.isEmpty()) v.set(feature, Double.parseDouble(value));
  }

  private static void applyProfile(
      List<io.lettuce.core.KeyValue<String, String>> p, Transaction tx, FeatureVector v) {
    if (!p.get(0).hasValue()) return; // cliente sem perfil: z-score e contagem desconhecidos
    double n = Double.parseDouble(p.get(0).getValue());
    v.set("customer.tx_count", n);
    if (n < MIN_PROFILE_N || !p.get(1).hasValue() || !p.get(2).hasValue()) return;
    double mean = Double.parseDouble(p.get(1).getValue());
    double std = Math.sqrt(Double.parseDouble(p.get(2).getValue()) / (n - 1));
    if (std > 0) v.set("customer.amount_zscore", (tx.getAmountMinor() / 100.0 - mean) / std);
  }

  CircuitBreaker.State circuit() {
    return breaker.state();
  }

  boolean connected() {
    return redis != null;
  }

  @Override
  public void destroy() {
    connector.shutdownNow();
    client.shutdown(Duration.ZERO, Duration.ofSeconds(2));
  }
}
