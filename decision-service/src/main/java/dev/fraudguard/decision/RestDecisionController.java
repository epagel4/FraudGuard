package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Transaction;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Adaptador REST fino (ADR-0001): JSON com os mesmos campos do protobuf, mesmo núcleo. */
@RestController
public class RestDecisionController {

  private final DecisionEngine engine;
  private final DecisionMetrics metrics;

  private final long defaultDeadlineNanos;

  public RestDecisionController(
      DecisionEngine engine, DecisionMetrics metrics, FraudGuardProperties props) {
    this.engine = engine;
    this.defaultDeadlineNanos = props.defaultDeadline().toNanos();
    this.metrics = metrics;
  }

  public record TransactionJson(
      String txId,
      String cardId,
      String customerId,
      String merchantId,
      int mcc,
      long amountMinor,
      String currency,
      long eventTimeMs,
      double lat,
      double lon,
      String country,
      String deviceId,
      String ip,
      Channel channel) {

    Transaction toProto() {
      var b =
          Transaction.newBuilder()
              .setMcc(mcc)
              .setAmountMinor(amountMinor)
              .setEventTimeMs(eventTimeMs)
              .setLat(lat)
              .setLon(lon);
      if (txId != null) b.setTxId(txId);
      if (cardId != null) b.setCardId(cardId);
      if (customerId != null) b.setCustomerId(customerId);
      if (merchantId != null) b.setMerchantId(merchantId);
      if (currency != null) b.setCurrency(currency);
      if (country != null) b.setCountry(country);
      if (deviceId != null) b.setDeviceId(deviceId);
      if (ip != null) b.setIp(ip);
      if (channel != null) b.setChannel(channel);
      return b.build();
    }
  }

  public record ReasonJson(String ruleId, int ruleVersion, int points, String message) {}

  public record DecisionJson(
      String txId,
      String outcome,
      int score,
      List<ReasonJson> reasons,
      long ruleSetVersion,
      boolean degraded,
      int evaluationMicros) {

    static DecisionJson of(Decision d) {
      return new DecisionJson(
          d.getTxId(),
          d.getOutcome().name(),
          d.getScore(),
          d.getReasonsList().stream()
              .map(
                  r ->
                      new ReasonJson(
                          r.getRuleId(), r.getRuleVersion(), r.getPoints(), r.getMessage()))
              .toList(),
          d.getRuleSetVersion(),
          d.getDegraded(),
          d.getEvaluationMicros());
    }
  }

  @PostMapping("/v1/decisions")
  public DecisionJson evaluate(
      @RequestBody TransactionJson tx,
      @RequestHeader(name = "X-Request-Deadline-Ms", required = false) Long deadlineMs) {
    long t0 = System.nanoTime();
    Decision d = null;
    try {
      long budget =
          deadlineMs == null || deadlineMs <= 0
              ? defaultDeadlineNanos
              : TimeUnit.MILLISECONDS.toNanos(Math.min(deadlineMs, 10_000));
      d = engine.evaluate(tx.toProto(), t0 + budget);
      return DecisionJson.of(d);
    } finally {
      metrics.record("rest", d, t0);
    }
  }

  @ExceptionHandler(TransactionValidator.InvalidTransactionException.class)
  ProblemDetail invalid(TransactionValidator.InvalidTransactionException e) {
    var pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "transação inválida");
    pd.setProperty("problems", e.problems);
    return pd;
  }
}
