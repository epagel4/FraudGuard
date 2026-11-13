package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Reason;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.rules.CompiledRuleSet;
import dev.fraudguard.rules.Evaluation;
import dev.fraudguard.rules.FeatureVector;
import dev.fraudguard.rules.RuleCompiler;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/**
 * Núcleo único das duas bordas (ADR-0001): transação → features → motor → decisão.
 *
 * <p>Fase 3: só features da própria transação e das listas locais. As features com estado ficam
 * desconhecidas (lógica de três valores: as regras que dependem delas não disparam). A Fase 4
 * acrescenta o Redis.
 */
@Component
public class DecisionEngine {

  private final AtomicReference<CompiledRuleSet> active = new AtomicReference<>();
  private final FraudGuardProperties props;

  public DecisionEngine(FraudGuardProperties props) {
    this.props = props;
    try (var in = props.rules().getInputStream()) {
      active.set(RuleCompiler.compile(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
    } catch (IOException e) {
      throw new UncheckedIOException("rule set inicial ilegível: " + props.rules(), e);
    }
  }

  public Decision evaluate(Transaction tx) {
    TransactionValidator.validate(tx);
    long t0 = System.nanoTime();
    CompiledRuleSet rs = active.get();
    FeatureVector v = rs.newVector();
    fillTransactionFeatures(tx, v);
    Evaluation e = rs.evaluate(v, Evaluation.Mode.FULL);
    int micros = (int) ((System.nanoTime() - t0) / 1_000);

    var d =
        Decision.newBuilder()
            .setTxId(tx.getTxId())
            .setOutcome(Outcome.valueOf(e.outcome().name()))
            .setScore(e.score())
            .setRuleSetVersion(e.ruleSetVersion())
            .setDegraded(e.degraded())
            .setEvaluationMicros(micros);
    for (Evaluation.Hit h : e.hits()) {
      d.addReasons(
          Reason.newBuilder()
              .setRuleId(h.ruleId())
              .setRuleVersion(h.ruleVersion())
              .setPoints(h.points())
              .setMessage(h.message()));
    }
    return d.build();
  }

  private void fillTransactionFeatures(Transaction tx, FeatureVector v) {
    // shortcut: assume moeda com 2 casas decimais; usar ISO 4217 (JPY = 0, BHD = 3) se houver
    // outras moedas no tráfego.
    v.set("tx.amount", tx.getAmountMinor() / 100.0);
    v.set("tx.mcc", tx.getMcc());
    // shortcut: hora em UTC; o fuso do portador não está no contrato.
    v.set("tx.hour", Instant.ofEpochMilli(tx.getEventTimeMs()).atOffset(ZoneOffset.UTC).getHour());
    if (!tx.getCountry().isEmpty()) v.set("tx.country", tx.getCountry());
    v.set("tx.channel", tx.getChannel().name());
    if (!tx.getDeviceId().isEmpty())
      v.set("device.blocked", props.blockedDevices().contains(tx.getDeviceId()));
    if (!tx.getIp().isEmpty()) v.set("ip.blocked", props.blockedIps().contains(tx.getIp()));
  }
}
