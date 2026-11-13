package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Reason;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.rules.CompiledRuleSet;
import dev.fraudguard.rules.Evaluation;
import dev.fraudguard.rules.FeatureVector;
import dev.fraudguard.rules.RuleCompiler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Núcleo único das duas bordas (ADR-0001): transação → features → motor → decisão.
 *
 * <p>Estado vem do Redis com orçamento duro ({@link RedisFeatureSource}); se não vier a tempo, a
 * avaliação é {@code STATELESS}: só regras sem estado, decisão mínima REVIEW, {@code
 * degraded=true}.
 *
 * <p>Regras em runtime (Fase 9): o rule set ativo e o shadow ficam num único objeto imutável,
 * trocado por {@link AtomicReference}; uma requisição usa o par inteiro antigo ou o novo, nunca uma
 * mistura. O shadow é avaliado com as mesmas features e não afeta a resposta: o custo é o de uma
 * avaliação do motor (165–666 ns, RuleEngineBenchmark), por isso roda inline.
 */
@Component
public class DecisionEngine {

  private static final Logger log = LoggerFactory.getLogger(DecisionEngine.class);

  /** Ativo, shadow (opcional) e o plano de busca da união dos dois: trocam juntos. */
  record Rules(CompiledRuleSet active, CompiledRuleSet shadow, FeaturePlan plan) {
    static Rules of(CompiledRuleSet active, CompiledRuleSet shadow) {
      return new Rules(active, shadow, FeaturePlan.of(active, shadow));
    }
  }

  private final AtomicReference<Rules> rules = new AtomicReference<>();
  private final RedisFeatureSource state;
  private final DecisionPublisher publisher;
  private final MeterRegistry registry;

  public DecisionEngine(
      FraudGuardProperties props,
      RedisFeatureSource state,
      DecisionPublisher publisher,
      MeterRegistry registry) {
    this.state = state;
    this.publisher = publisher;
    this.registry = registry;
    try (var in = props.rules().getInputStream()) {
      // v0 embutida: ponto de partida até o tópico rule-set-changes trazer a versão ativa (o banco
      // numera a partir de 1, então "v0" sempre significa "nenhuma ativação ainda")
      var rs = RuleCompiler.compile(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      rules.set(Rules.of(rs, null));
    } catch (IOException e) {
      throw new UncheckedIOException("rule set inicial ilegível: " + props.rules(), e);
    }
  }

  Rules rules() {
    return rules.get();
  }

  /** Troca o rule set ativo sem restart. */
  void activate(CompiledRuleSet rs) {
    Rules now = rules.updateAndGet(r -> Rules.of(rs, r.shadow()));
    log.info(
        "rule set ativo: v{} (shadow: {})",
        rs.version(),
        now.shadow() == null ? "—" : "v" + now.shadow().version());
  }

  /** Liga ({@code rs != null}) ou desliga o shadow. */
  void shadow(CompiledRuleSet rs) {
    rules.updateAndGet(r -> Rules.of(r.active(), rs));
    log.info("rule set shadow: {}", rs == null ? "desligado" : "v" + rs.version());
  }

  /**
   * @param deadlineNanos prazo absoluto do cliente, em {@link System#nanoTime()}
   */
  public Decision evaluate(Transaction tx, long deadlineNanos) {
    TransactionValidator.validate(tx);
    long t0 = System.nanoTime();
    Rules r = rules.get();
    FeatureVector v = r.active().newVector();
    FeatureVector sv = r.shadow() == null ? null : r.shadow().newVector();
    Features f = new Features(v, sv);
    fillTransactionFeatures(tx, f);
    boolean full = state.fill(tx, r.plan(), f, deadlineNanos);
    Evaluation.Mode mode = full ? Evaluation.Mode.FULL : Evaluation.Mode.STATELESS;
    Evaluation e = r.active().evaluate(v, mode);
    int micros = (int) ((System.nanoTime() - t0) / 1_000);
    Decision decision = toDecision(tx, e, micros);

    Decision shadow = null;
    if (sv != null) {
      shadow = toDecision(tx, r.shadow().evaluate(sv, mode), 0);
      shadowCounter(decision.getOutcome(), shadow.getOutcome()).increment();
    }
    publisher.publish(tx, decision, shadow);
    return decision;
  }

  private Counter shadowCounter(Outcome active, Outcome shadow) {
    // 9 combinações no máximo; o registry devolve o mesmo contador
    return Counter.builder("fraudguard.shadow")
        .tag("active", active.name())
        .tag("shadow", shadow.name())
        .register(registry);
  }

  private static Decision toDecision(Transaction tx, Evaluation e, int micros) {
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

  private static void fillTransactionFeatures(Transaction tx, Features v) {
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
