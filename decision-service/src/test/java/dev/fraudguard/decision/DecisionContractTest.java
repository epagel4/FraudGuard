package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.DecisionServiceGrpc;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;

/** ADR-0001: a mesma transação produz a mesma decisão nas duas bordas. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"fraudguard.grpc-port=0", "fraudguard.kafka.enabled=false"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DecisionContractTest extends RedisTestSupport {

  @Autowired GrpcServer grpcServer;
  @Autowired TestRestTemplate rest;
  @Autowired RedisFeatureSource state;

  ManagedChannel channel;
  DecisionServiceGrpc.DecisionServiceBlockingStub grpc;

  @BeforeAll
  void connect() throws InterruptedException {
    awaitConnected(state);
    var cli = redisCli(REDIS);
    cli.sadd("bl:device", "dev-bad");
    cli.sadd("bl:ip", "10.6.6.6");
    channel =
        ManagedChannelBuilder.forAddress("localhost", grpcServer.port()).usePlaintext().build();
    grpc = DecisionServiceGrpc.newBlockingStub(channel);
  }

  @AfterAll
  void close() throws InterruptedException {
    channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
  }

  /** Cartão novo a cada transação: sem histórico, as regras com estado não disparam. */
  static Transaction.Builder tx() {
    String id = UUID.randomUUID().toString();
    return Transaction.newBuilder()
        .setTxId("tx-" + id)
        .setCardId("card-" + id)
        .setCustomerId("cust-1")
        .setMerchantId("m-1")
        .setMcc(5411)
        .setAmountMinor(12_345)
        .setCurrency("BRL")
        .setEventTimeMs(System.currentTimeMillis())
        .setLat(-23.55)
        .setLon(-46.63)
        .setCountry("BR")
        .setDeviceId("dev-1")
        .setIp("10.0.0.1")
        .setChannel(Channel.ECOMMERCE);
  }

  Decision viaGrpc(Transaction t) {
    return grpc.withDeadlineAfter(2, TimeUnit.SECONDS).evaluate(t);
  }

  RestDecisionController.DecisionJson viaRest(Transaction t) {
    var body =
        new RestDecisionController.TransactionJson(
            t.getTxId(),
            t.getCardId(),
            t.getCustomerId(),
            t.getMerchantId(),
            t.getMcc(),
            t.getAmountMinor(),
            t.getCurrency(),
            t.getEventTimeMs(),
            t.getLat(),
            t.getLon(),
            t.getCountry(),
            t.getDeviceId(),
            t.getIp(),
            t.getChannel());
    var r = rest.postForEntity("/v1/decisions", body, RestDecisionController.DecisionJson.class);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
    return r.getBody();
  }

  void assertSameOnBothEdges(Transaction t, Outcome expected, int score) {
    Decision g = viaGrpc(t);
    var r = viaRest(t);
    assertThat(g.getOutcome()).isEqualTo(expected);
    assertThat(g.getScore()).isEqualTo(score);
    // evaluationMicros é medição, não contrato; mesma tx nas duas bordas (retry idempotente)
    assertThat(r)
        .usingRecursiveComparison()
        .ignoringFields("evaluationMicros")
        .isEqualTo(RestDecisionController.DecisionJson.of(g));
  }

  static long lastUtc0310() {
    var today = LocalDate.now(ZoneOffset.UTC).atTime(3, 10).toInstant(ZoneOffset.UTC);
    return (today.isAfter(Instant.now()) ? today.minus(Duration.ofDays(1)) : today).toEpochMilli();
  }

  @Test
  void ordinaryPurchaseIsApproved() {
    assertSameOnBothEdges(tx().build(), Outcome.APPROVE, 0);
  }

  @Test
  void highAmountScoresButStaysBelowReview() {
    Decision d = viaGrpc(tx().setAmountMinor(600_000).build());
    assertThat(d.getReasonsList()).extracting("message").containsExactly("valor alto: 6000");
    assertSameOnBothEdges(tx().setAmountMinor(600_000).build(), Outcome.APPROVE, 300);
  }

  @Test
  void riskyMccAtNightPlusHighAmountIsReview() {
    var t = tx().setMcc(6051).setAmountMinor(600_000).setEventTimeMs(lastUtc0310()).build();
    assertSameOnBothEdges(t, Outcome.REVIEW, 550);
  }

  @Test
  void blockedDeviceIsDenied() {
    assertSameOnBothEdges(tx().setDeviceId("dev-bad").build(), Outcome.DENY, 1000);
  }

  @Test
  void blockedIpIsDenied() {
    assertSameOnBothEdges(tx().setIp("10.6.6.6").build(), Outcome.DENY, 700);
  }

  @Test
  void cardWithoutHistoryIsNotPunished() {
    // sem posição anterior, sem perfil, sem dispositivos: features desconhecidas, regras não
    // disparam
    Decision d = viaGrpc(tx().setAmountMinor(1_000_000).build());
    assertThat(d.getReasonsList()).extracting("ruleId").containsExactly("high-amount");
    assertThat(d.getDegraded()).isFalse();
  }

  @Test
  void invalidTransactionIsRejectedOnBothEdges() {
    var bad = tx().setTxId("").setAmountMinor(-1).setChannel(Channel.CHANNEL_UNSPECIFIED).build();
    assertThatThrownBy(() -> viaGrpc(bad))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            e -> {
              assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
              assertThat(e.getStatus().getDescription()).contains("txId", "amountMinor", "channel");
            });

    var stale = tx().setEventTimeMs(System.currentTimeMillis() - Duration.ofDays(8).toMillis());
    assertThatThrownBy(() -> viaGrpc(stale.build())).hasMessageContaining("eventTimeMs");

    var r = rest.postForEntity("/v1/decisions", Map.of("cardId", "c"), Map.class);
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(r.getBody().get("problems").toString()).contains("txId", "eventTimeMs", "channel");

    var unknownChannel =
        rest.postForEntity("/v1/decisions", Map.of("txId", "t", "channel", "TELEPATHY"), Map.class);
    assertThat(unknownChannel.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }
}
