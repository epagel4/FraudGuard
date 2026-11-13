package dev.fraudguard.stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.fraudguard.proto.v1.AlertType;
import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.CustomerProfile;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.FraudAlert;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FraudTopologyTest {

  static final long MIN = 60_000;
  static final long T0 = Instant.parse("2026-11-13T12:00:00Z").toEpochMilli();

  TopologyTestDriver driver;
  TestInputTopic<String, TransactionEvent> in;
  TestOutputTopic<String, FraudAlert> alerts;
  TestOutputTopic<String, CustomerProfile> profiles;

  @BeforeEach
  void setUp() {
    var p = new Properties();
    p.put(StreamsConfig.APPLICATION_ID_CONFIG, "test");
    p.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "dummy:9092");
    p.put(StreamsConfig.PROCESSING_GUARANTEE_CONFIG, StreamsConfig.EXACTLY_ONCE_V2);
    // sem cache: cada atualização sai na hora (o cache de produção só agrupa, não muda o resultado)
    p.put(StreamsConfig.STATESTORE_CACHE_MAX_BYTES_CONFIG, 0);
    driver = new TopologyTestDriver(FraudTopology.build(FraudTopology.Config.defaults()), p);
    in =
        driver.createInputTopic(
            FraudTopology.TRANSACTIONS,
            Serdes.String().serializer(),
            FraudTopology.EVENT.serializer());
    alerts =
        driver.createOutputTopic(
            FraudTopology.ALERTS,
            Serdes.String().deserializer(),
            FraudTopology.ALERT.deserializer());
    profiles =
        driver.createOutputTopic(
            FraudTopology.PROFILES,
            Serdes.String().deserializer(),
            FraudTopology.PROFILE.deserializer());
  }

  @AfterEach
  void tearDown() {
    driver.close();
  }

  static Transaction.Builder tx(String card, long at) {
    return Transaction.newBuilder()
        .setTxId(UUID.randomUUID().toString())
        .setCardId(card)
        .setCustomerId("cust-" + card)
        .setAmountMinor(10_000)
        .setEventTimeMs(at)
        .setDeviceId("dev-a")
        .setChannel(Channel.ECOMMERCE);
  }

  void send(Transaction.Builder t) {
    Transaction tx = t.build();
    in.pipeInput(
        tx.getCardId(),
        TransactionEvent.newBuilder().setTx(tx).build(),
        Instant.ofEpochMilli(tx.getEventTimeMs()));
  }

  List<FraudAlert> alertsOf(AlertType type) {
    return alerts.readValuesToList().stream().filter(a -> a.getType() == type).toList();
  }

  @Test
  void velocityAlertsOncePerBurst() {
    for (int i = 0; i < 5; i++) send(tx("c1", T0 + i * MIN));
    assertThat(alertsOf(AlertType.VELOCITY)).isEmpty();
    for (int i = 5; i < 9; i++) send(tx("c1", T0 + i * MIN)); // 6ª a 9ª: uma rajada só
    var a = alertsOf(AlertType.VELOCITY);
    assertThat(a).hasSize(1);
    assertThat(a.get(0).getDetail()).isEqualTo("6 transações em 10 min");
    assertThat(a.get(0).getCardId()).isEqualTo("c1");
  }

  @Test
  void newBurstAfterTheWindowAlertsAgain() {
    for (int i = 0; i < 6; i++) send(tx("c1", T0 + i * MIN));
    for (int i = 0; i < 6; i++) send(tx("c1", T0 + 60 * MIN + i * MIN));
    assertThat(alertsOf(AlertType.VELOCITY)).hasSize(2);
  }

  @Test
  void spreadOutTransactionsDoNotAlert() {
    for (int i = 0; i < 20; i++) send(tx("c1", T0 + i * 3 * MIN)); // ~3-4 por janela de 10 min
    assertThat(alertsOf(AlertType.VELOCITY)).isEmpty();
  }

  @Test
  void lateEventWithinGraceStillCounts() {
    for (int i = 0; i < 5; i++) send(tx("c1", T0 + i * MIN));
    send(tx("other", T0 + 4 * MIN + 30_000)); // tempo do stream avança
    send(tx("c1", T0 + 2 * MIN + 30_000)); // chega atrasado, mas dentro da janela e do grace
    assertThat(alertsOf(AlertType.VELOCITY)).hasSize(1);
  }

  @Test
  void eventLaterThanGraceIsDropped() {
    for (int i = 0; i < 5; i++) send(tx("c1", T0 + i * MIN));
    send(tx("other", T0 + 30 * MIN)); // stream time 26 min além da janela: fora do grace de 1 min
    send(tx("c1", T0 + 3 * MIN));
    assertThat(alertsOf(AlertType.VELOCITY)).isEmpty();
  }

  @Test
  void impossibleTravelBetweenPhysicalPurchases() {
    send(tx("c1", T0).setChannel(Channel.POS).setLat(-23.55).setLon(-46.63));
    send(tx("c1", T0 + 60 * MIN).setChannel(Channel.POS).setLat(38.72).setLon(-9.14));
    var a = alertsOf(AlertType.IMPOSSIBLE_TRAVEL);
    assertThat(a).hasSize(1);
    assertThat(a.get(0).getDetail()).isEqualTo("7949 km em 60 min (7949 km/h)");
  }

  @Test
  void ecommerceAndShortHopsDoNotAlert() {
    send(tx("c1", T0).setChannel(Channel.POS).setLat(-23.55).setLon(-46.63));
    send(tx("c1", T0 + MIN).setChannel(Channel.ECOMMERCE).setLat(38.72).setLon(-9.14));
    send(tx("c1", T0 + 2 * MIN).setChannel(Channel.POS).setLat(-23.56).setLon(-46.64)); // ~1,5 km
    send(tx("c1", T0 + 120 * MIN).setChannel(Channel.POS).setLat(-22.91).setLon(-43.17)); // Rio, 2h
    assertThat(alertsOf(AlertType.IMPOSSIBLE_TRAVEL)).isEmpty();
  }

  @Test
  void lateEventComparesButDoesNotMoveTheCard() {
    send(tx("c1", T0 + 60 * MIN).setChannel(Channel.POS).setLat(-23.55).setLon(-46.63));
    send(tx("c1", T0).setChannel(Channel.POS).setLat(38.72).setLon(-9.14)); // atrasado, Lisboa
    assertThat(alertsOf(AlertType.IMPOSSIBLE_TRAVEL)).hasSize(1);
    send(tx("c1", T0 + 180 * MIN).setChannel(Channel.POS).setLat(-23.56).setLon(-46.64));
    // compara com São Paulo (a posição mais nova), não com Lisboa
    assertThat(alertsOf(AlertType.IMPOSSIBLE_TRAVEL)).isEmpty();
  }

  @Test
  void deviceOfANonApprovedTransactionIsNotLearned() {
    send(tx("c1", T0).setDeviceId("dev-a"));
    Transaction fraud = tx("c1", T0 + MIN).setDeviceId("dev-fraudster").build();
    in.pipeInput(
        "c1",
        TransactionEvent.newBuilder()
            .setTx(fraud)
            .setDecision(Decision.newBuilder().setOutcome(Outcome.DENY))
            .build(),
        Instant.ofEpochMilli(fraud.getEventTimeMs()));
    CustomerProfile p = profiles.readKeyValuesToMap().get("cust-c1");
    assertThat(p.getN()).isEqualTo(2); // o valor entra na média
    assertThat(p.getDevicesList()).containsExactly("dev-a"); // o dispositivo, não
  }

  @Test
  void profileMatchesTwoPassStatistics() {
    var rnd = new Random(42);
    // 200 eventos: o TopologyTestDriver confirma (e faz flush do RocksDB) a cada registro
    double[] xs = new double[200];
    for (int i = 0; i < xs.length; i++) {
      long cents = 100 + (long) Math.exp(rnd.nextDouble() * 11);
      xs[i] = cents / 100.0;
      send(tx("c1", T0 + i * MIN).setAmountMinor(cents).setDeviceId("dev-" + (i % 70)));
    }
    Map<String, CustomerProfile> last = profiles.readKeyValuesToMap();
    CustomerProfile p = last.get("cust-c1");
    double mean = java.util.Arrays.stream(xs).average().orElseThrow();
    double var =
        java.util.Arrays.stream(xs).map(x -> (x - mean) * (x - mean)).sum() / (xs.length - 1);
    assertThat(p.getN()).isEqualTo(200);
    assertThat(p.getMean()).isCloseTo(mean, within(1e-9 * Math.abs(mean)));
    assertThat(p.getM2() / (p.getN() - 1)).isCloseTo(var, within(1e-9 * var));
    // os 50 mais recentes: i = 150..199 → dev-10..dev-59, em ordem de uso
    assertThat(p.getDevicesList())
        .hasSize(50)
        .startsWith("dev-10")
        .endsWith("dev-59")
        .doesNotContain("dev-9", "dev-60");
  }
}
