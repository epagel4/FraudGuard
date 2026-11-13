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
 * <p>Estado vem do Redis com orçamento duro ({@link RedisFeatureSource}); se não vier a tempo, a
 * avaliação é {@code STATELESS}: só regras sem estado, decisão mínima REVIEW, {@code
 * degraded=true}.
 */
@Component
public class DecisionEngine {

  /** Rule set e o plano de busca dele trocam juntos: uma requisição nunca mistura versões. */
  private record Active(CompiledRuleSet rules, FeaturePlan plan) {}

  private final AtomicReference<Active> active = new AtomicReference<>();
  private final RedisFeatureSource state;
  private final DecisionPublisher publisher;

  public DecisionEngine(
      FraudGuardProperties props, RedisFeatureSource state, DecisionPublisher publisher) {
    this.state = state;
    this.publisher = publisher;
    try (var in = props.rules().getInputStream()) {
      var rs = RuleCompiler.compile(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      active.set(new Active(rs, FeaturePlan.of(rs)));
    } catch (IOException e) {
      throw new UncheckedIOException("rule set inicial ilegível: " + props.rules(), e);
    }
  }

  /**
   * @param deadlineNanos prazo absoluto do cliente, em {@link System#nanoTime()}
   */
  public Decision evaluate(Transaction tx, long deadlineNanos) {
    TransactionValidator.validate(tx);
    long t0 = System.nanoTime();
    Active a = active.get();
    FeatureVector v = a.rules().newVector();
    fillTransactionFeatures(tx, v);
    boolean full = state.fill(tx, a.plan(), v, deadlineNanos);
    Evaluation e = a.rules().evaluate(v, full ? Evaluation.Mode.FULL : Evaluation.Mode.STATELESS);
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
    Decision decision = d.build();
    publisher.publish(tx, decision);
    return decision;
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
  }
}
