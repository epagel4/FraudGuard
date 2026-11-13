package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/**
 * Critério de aceite: o Redis fora não derruba nem trava o endpoint. Container próprio (pausado
 * aqui), para não afetar os outros testes. Pausa = pior caso: a conexão continua aberta e não
 * responde (timeout), em vez de recusar na hora.
 */
@SpringBootTest(
    properties = {
      "fraudguard.grpc-port=0",
      "fraudguard.redis.timeout=5ms",
      "fraudguard.redis.breaker-min-calls=3",
      "fraudguard.redis.breaker-window=100ms",
      "fraudguard.redis.breaker-open=300ms",
      "fraudguard.kafka.enabled=false"
    })
class RedisOutageTest {

  static final GenericContainer<?> OWN =
      new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

  static {
    OWN.start();
  }

  @DynamicPropertySource
  static void redis(DynamicPropertyRegistry r) {
    r.add("fraudguard.redis.uri", () -> RedisTestSupport.uri(OWN));
  }

  @Autowired DecisionEngine engine;
  @Autowired RedisFeatureSource state;

  Transaction tx(String device) {
    return Transaction.newBuilder()
        .setTxId(UUID.randomUUID().toString())
        .setCardId("card-1")
        .setMcc(5411)
        .setAmountMinor(10_000)
        .setEventTimeMs(System.currentTimeMillis())
        .setDeviceId(device)
        .setChannel(Channel.ECOMMERCE)
        .build();
  }

  Decision timed(Transaction t, long maxMillis) {
    long t0 = System.nanoTime();
    Decision d = engine.evaluate(t, t0 + 30_000_000L);
    assertThat((System.nanoTime() - t0) / 1e6).as("ms").isLessThan(maxMillis);
    return d;
  }

  @Test
  void pausedRedisDegradesToStatelessReviewWithinBudget() throws Exception {
    RedisTestSupport.awaitConnected(state);
    RedisTestSupport.redisCli(OWN).sadd("bl:device", "dev-bad");
    // aquece o caminho e o cache local da lista de bloqueio
    for (int i = 0; i < 50; i++) engine.evaluate(tx("dev-1"), System.nanoTime() + 1_000_000_000L);
    engine.evaluate(tx("dev-bad"), System.nanoTime() + 1_000_000_000L);
    assertThat(engine.evaluate(tx("dev-1"), System.nanoTime() + 1_000_000_000L).getDegraded())
        .isFalse();

    Thread.sleep(150); // o aquecimento sai da janela do disjuntor

    var docker = OWN.getDockerClient();
    docker.pauseContainerCmd(OWN.getContainerId()).exec();
    try {
      // timeouts: decide sem estado, REVIEW mínimo, dentro do orçamento (5 ms + folga do CI)
      for (int i = 0; i < 3; i++) {
        Decision d = timed(tx("dev-1"), 25);
        assertThat(d.getDegraded()).isTrue();
        assertThat(d.getOutcome()).isEqualTo(Outcome.REVIEW);
      }
      assertThat(state.circuit()).isEqualTo(CircuitBreaker.State.OPEN);
      // circuito aberto: nem tenta o Redis
      Decision fast = timed(tx("dev-1"), 5);
      assertThat(fast.getDegraded()).isTrue();
      // a lista de bloqueio em cache continua valendo sem Redis
      assertThat(timed(tx("dev-bad"), 5).getOutcome()).isEqualTo(Outcome.DENY);
    } finally {
      docker.unpauseContainerCmd(OWN.getContainerId()).exec();
    }

    // depois do tempo aberto, a chamada de teste fecha o circuito e o estado volta
    Thread.sleep(400);
    Decision back = null;
    for (int i = 0; i < 20 && (back == null || back.getDegraded()); i++) {
      back = engine.evaluate(tx("dev-1"), System.nanoTime() + 1_000_000_000L);
      Thread.sleep(50);
    }
    assertThat(back.getDegraded()).isFalse();
    assertThat(state.circuit()).isEqualTo(CircuitBreaker.State.CLOSED);
  }
}
