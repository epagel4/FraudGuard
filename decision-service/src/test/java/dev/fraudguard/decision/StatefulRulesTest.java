package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Reason;
import dev.fraudguard.proto.v1.Transaction;
import io.lettuce.core.api.sync.RedisCommands;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** As regras com estado do default-ruleset contra o script Lua num Redis real. */
@SpringBootTest(properties = {"fraudguard.grpc-port=0", "fraudguard.kafka.enabled=false"})
class StatefulRulesTest extends RedisTestSupport {

  static final long MIN = 60_000;

  @Autowired DecisionEngine engine;
  @Autowired RedisFeatureSource state;

  RedisCommands<String, String> cli = redisCli(REDIS);
  String card;
  String customer;
  long now;

  @BeforeEach
  void fresh() throws InterruptedException {
    awaitConnected(state);
    card = "card-" + UUID.randomUUID();
    customer = "cust-" + UUID.randomUUID();
    now = System.currentTimeMillis() - 180 * MIN;
  }

  Transaction.Builder tx(long at) {
    return Transaction.newBuilder()
        .setTxId(UUID.randomUUID().toString())
        .setCardId(card)
        .setCustomerId(customer)
        .setMcc(5411)
        .setAmountMinor(10_000)
        .setEventTimeMs(at)
        .setDeviceId("dev-a")
        .setChannel(Channel.ECOMMERCE);
  }

  Decision eval(Transaction t) {
    return engine.evaluate(t, System.nanoTime() + 1_000_000_000L);
  }

  static Map<String, String> reasons(Decision d) {
    return d.getReasonsList().stream()
        .collect(java.util.stream.Collectors.toMap(Reason::getRuleId, Reason::getMessage));
  }

  @Test
  void velocityCountsTheCurrentTransaction() {
    for (int i = 0; i < 5; i++) {
      assertThat(reasons(eval(tx(now + i * MIN).build()))).doesNotContainKey("velocity-card-10m");
    }
    Decision sixth = eval(tx(now + 5 * MIN).build());
    assertThat(reasons(sixth))
        .containsEntry("velocity-card-10m", "6 transações do cartão em 10 min");
    assertThat(sixth.getDegraded()).isFalse();
  }

  @Test
  void retryOfTheSameTransactionIsNotCountedTwice() {
    Transaction same = tx(now).build();
    for (int i = 0; i < 10; i++) eval(same);
    for (int i = 1; i < 5; i++) eval(tx(now + i * MIN).build());
    // 1 (repetida 10x) + 4 = 5: ainda não passa de 5
    assertThat(reasons(eval(tx(now + 5 * MIN).build())))
        .containsEntry("velocity-card-10m", "6 transações do cartão em 10 min");
    var fresh = "card-" + UUID.randomUUID();
    card = fresh;
    for (int i = 0; i < 10; i++) eval(tx(now).setTxId("retry").build());
    assertThat(reasons(eval(tx(now + MIN).build()))).doesNotContainKey("velocity-card-10m");
  }

  @Test
  void transactionsOutsideTheWindowDoNotCount() {
    for (int i = 0; i < 5; i++) eval(tx(now + i * MIN).build());
    // 11 min depois da primeira: só 4 + a atual dentro dos 10 min
    assertThat(reasons(eval(tx(now + 11 * MIN).build()))).doesNotContainKey("velocity-card-10m");
  }

  @Test
  void impossibleTravelBetweenPhysicalPurchases() {
    // São Paulo → Lisboa: 7948,6 km pela fórmula de haversine (conferido fora do Redis)
    eval(tx(now).setChannel(Channel.POS).setLat(-23.55).setLon(-46.63).build());
    Decision lisbon =
        eval(tx(now + 60 * MIN).setChannel(Channel.POS).setLat(38.72).setLon(-9.14).build());
    assertThat(reasons(lisbon))
        .containsEntry("impossible-travel", "7948.6 km em 60 min (7948.6 km/h)");
    assertThat(lisbon.getOutcome()).isEqualTo(Outcome.REVIEW);
  }

  @Test
  void ecommerceDoesNotMoveTheCard() {
    eval(tx(now).setChannel(Channel.POS).setLat(-23.55).setLon(-46.63).build());
    // geolocalização de IP não é posição do cartão
    eval(tx(now + 10 * MIN).setChannel(Channel.ECOMMERCE).setLat(38.72).setLon(-9.14).build());
    Decision rio =
        eval(tx(now + 120 * MIN).setChannel(Channel.POS).setLat(-22.91).setLon(-43.17).build());
    assertThat(reasons(rio)).doesNotContainKey("impossible-travel");
  }

  @Test
  void amountAnomalyNeedsEnoughHistory() {
    // média 100, desvio 25 (m2 = (n-1) * 25²)
    cli.hset("{u:" + customer + "}:prof", Map.of("n", "20", "mean", "100", "m2", "11875"));
    assertThat(reasons(eval(tx(now).setAmountMinor(30_000).build())))
        .containsEntry("amount-anomaly", "valor 8 desvios acima da média do cliente");

    customer = "cust-" + UUID.randomUUID();
    cli.hset("{u:" + customer + "}:prof", Map.of("n", "5", "mean", "100", "m2", "2500"));
    assertThat(reasons(eval(tx(now).setAmountMinor(30_000).build())))
        .doesNotContainKey("amount-anomaly");
  }

  @Test
  void newDeviceOnlyCountsForCustomersWithKnownDevices() {
    cli.sadd("{u:" + customer + "}:dev", "dev-a");
    assertThat(reasons(eval(tx(now).setDeviceId("dev-b").setAmountMinor(250_000).build())))
        .containsKey("new-device-high-value");
    assertThat(reasons(eval(tx(now).setDeviceId("dev-a").setAmountMinor(250_000).build())))
        .doesNotContainKey("new-device-high-value");

    customer = "cust-" + UUID.randomUUID(); // sem dispositivos conhecidos: desconhecido
    assertThat(reasons(eval(tx(now).setDeviceId("dev-b").setAmountMinor(250_000).build())))
        .doesNotContainKey("new-device-high-value");
  }

  @Test
  void asyncFlagForcesReview() {
    cli.set("{c:" + card + "}:flag", "1");
    Decision d = eval(tx(now).build());
    assertThat(reasons(d)).containsKey("card-flagged");
    assertThat(d.getOutcome()).isEqualTo(Outcome.REVIEW);
  }
}
