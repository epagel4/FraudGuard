package dev.fraudguard.decision;

import dev.fraudguard.rules.CompiledRuleSet;
import dev.fraudguard.rules.Evaluation;
import dev.fraudguard.rules.FeatureKey;
import dev.fraudguard.rules.FeatureVector;
import dev.fraudguard.rules.RuleCompiler;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * O motor de regras isolado, com o default-ruleset (9 regras): preencher o vetor de features e
 * avaliar. ADR-0003 deixou o custo para ser medido aqui.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 5)
@Fork(1)
@State(Scope.Thread)
public class RuleEngineBenchmark {

  static final FeatureKey COUNT_10M = FeatureKey.of("card.count", Duration.ofMinutes(10));
  static final FeatureKey SUM_10M = FeatureKey.of("card.amount_sum", Duration.ofMinutes(10));

  CompiledRuleSet rs;

  @Setup
  public void setup() throws Exception {
    try (var in = RuleEngineBenchmark.class.getResourceAsStream("/rules/default-ruleset.json")) {
      rs = RuleCompiler.compile(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  static FeatureVector fill(FeatureVector v, boolean suspicious) {
    v.set("tx.amount", suspicious ? 6000 : 123.45);
    v.set("tx.mcc", 5411);
    v.set("tx.hour", 14);
    v.set("tx.country", "BR");
    v.set("tx.channel", "POS");
    v.set("device.blocked", false);
    v.set("ip.blocked", false);
    v.set(COUNT_10M, suspicious ? 7 : 1);
    v.set(SUM_10M, 300);
    v.set("card.km_from_last", suspicious ? 7948 : 3);
    v.set("card.minutes_since_last", 60);
    v.set("card.geo_speed_kmh", suspicious ? 7948 : 3);
    v.set("card.flagged", false);
    v.set("customer.tx_count", 30);
    v.set("customer.amount_zscore", suspicious ? 9 : 0.3);
    v.set("device.is_new", suspicious);
    return v;
  }

  /** Caso comum: nenhuma regra dispara. */
  @Benchmark
  public Evaluation legit() {
    return rs.evaluate(fill(rs.newVector(), false), Evaluation.Mode.FULL);
  }

  /** Pior caso: 7 regras disparam e cada motivo é renderizado. */
  @Benchmark
  public Evaluation suspicious() {
    return rs.evaluate(fill(rs.newVector(), true), Evaluation.Mode.FULL);
  }
}
