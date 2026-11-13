package dev.fraudguard.rules;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.rules.Evaluation.Mode;
import org.junit.jupiter.api.Test;

class EvaluationTest {

  private static CompiledRuleSet set(String... rules) {
    return RuleCompiler.compile(
        "{\"version\":7,\"thresholds\":{\"review\":400,\"deny\":700},\"rules\":["
            + String.join(",", rules)
            + "]}");
  }

  private static String rule(String id, String when, String then) {
    return "{\"id\":\"" + id + "\",\"when\":" + when + ",\"then\":" + then + "}";
  }

  static final String AMOUNT_GT_100 = "{\"gt\":[{\"f\":\"tx.amount\"},{\"v\":100}]}";

  @Test
  void scoreIsCappedAndThresholdsDecide() {
    var s =
        set(
            rule("rule-a", AMOUNT_GT_100, "{\"points\":600}"),
            rule("rule-b", AMOUNT_GT_100, "{\"points\":600}"));
    var e = s.evaluate(s.newVector().set("tx.amount", 500), Mode.FULL);
    assertThat(e.score()).isEqualTo(1000);
    assertThat(e.outcome()).isEqualTo(Outcome.DENY);
    assertThat(e.ruleSetVersion()).isEqualTo(7);
  }

  @Test
  void outcomeFloorRaisesTheDecisionButNeverLowersIt() {
    var blocked =
        rule(
            "blocked-ip",
            "{\"eq\":[{\"f\":\"ip.blocked\"},{\"v\":true}]}",
            "{\"points\":0,\"outcome\":\"DENY\"}");
    var s = set(blocked);
    assertThat(s.evaluate(s.newVector().set("ip.blocked", true), Mode.FULL).outcome())
        .isEqualTo(Outcome.DENY);

    var reviewFloor = set(rule("rule-a", AMOUNT_GT_100, "{\"points\":800,\"outcome\":\"REVIEW\"}"));
    assertThat(
            reviewFloor
                .evaluate(reviewFloor.newVector().set("tx.amount", 500), Mode.FULL)
                .outcome())
        .isEqualTo(Outcome.DENY);
  }

  @Test
  void reasonsAreOrderedByPointsThenId() {
    var s =
        set(
            rule("zeta", AMOUNT_GT_100, "{\"points\":100}"),
            rule("alpha", AMOUNT_GT_100, "{\"points\":100}"),
            rule("big", AMOUNT_GT_100, "{\"points\":300}"));
    assertThat(s.evaluate(s.newVector().set("tx.amount", 500), Mode.FULL).hits())
        .extracting(Evaluation.Hit::ruleId)
        .containsExactly("big", "alpha", "zeta");
  }

  @Test
  void statelessModeSkipsStatefulRulesAndNeverApproves() {
    var stateful =
        rule(
            "velocity",
            "{\"gt\":[{\"f\":\"card.count\",\"window\":\"PT5M\"},{\"v\":3}]}",
            "{\"points\":900}");
    var stateless = rule("amount", AMOUNT_GT_100, "{\"points\":100}");
    var s = set(stateful, stateless);
    var v =
        s.newVector()
            .set("tx.amount", 500)
            .set(FeatureKey.of("card.count", java.time.Duration.ofMinutes(5)), 10);

    var degraded = s.evaluate(v, Mode.STATELESS);
    assertThat(degraded.hits()).extracting(Evaluation.Hit::ruleId).containsExactly("amount");
    assertThat(degraded.outcome()).isEqualTo(Outcome.REVIEW);
    assertThat(degraded.degraded()).isTrue();
    assertThat(s.evaluate(s.newVector(), Mode.STATELESS).outcome())
        .as("sem nenhum hit, ainda REVIEW")
        .isEqualTo(Outcome.REVIEW);
    assertThat(s.evaluate(v, Mode.FULL).outcome()).isEqualTo(Outcome.DENY);
  }

  @Test
  void declaredRedisDependencyMakesARuleStatefulEvenWithStatelessFeatures() {
    var s =
        set(
            "{\"id\":\"rule-x\",\"when\":"
                + AMOUNT_GT_100
                + ",\"then\":{\"points\":100},\"requires\":[\"redis\"]}");
    assertThat(s.evaluate(s.newVector().set("tx.amount", 500), Mode.STATELESS).hits()).isEmpty();
  }

  @Test
  void unknownFeaturesNeverFireNotEvenUnderNegation() {
    var s =
        set(
            rule(
                "neg",
                "{\"not\":{\"gt\":[{\"f\":\"customer.amount_zscore\"},{\"v\":3}]}}",
                "{\"points\":100}"));
    assertThat(s.evaluate(s.newVector(), Mode.FULL).hits())
        .as("not(desconhecido) não é verdadeiro")
        .isEmpty();
    assertThat(s.evaluate(s.newVector().set("customer.amount_zscore", 1), Mode.FULL).hits())
        .hasSize(1);
  }

  @Test
  void featuresNotUsedByTheRuleSetAreIgnoredWhenFilling() {
    var s = set(rule("rule-a", AMOUNT_GT_100, "{\"points\":100}"));
    var v =
        s.newVector().set("tx.amount", 500).set("card.geo_speed_kmh", 9999).set("tx.country", "BR");
    assertThat(s.evaluate(v, Mode.FULL).score()).isEqualTo(100);
    assertThat(s.requiredFeatures()).containsExactly(FeatureKey.of("tx.amount"));
  }

  @Test
  void operatorsOverAllTypes() {
    var s =
        set(
            rule(
                "in-country",
                "{\"in\":[{\"f\":\"tx.country\"},{\"v\":[\"KP\",\"IR\"]}]}",
                "{\"points\":1}"),
            rule("in-mcc", "{\"in\":[{\"f\":\"tx.mcc\"},{\"v\":[7995,6051]}]}", "{\"points\":2}"),
            rule(
                "night",
                "{\"between\":[{\"f\":\"tx.hour\"},{\"v\":0},{\"v\":5}]}",
                "{\"points\":4}"),
            rule(
                "sum-vs-amount",
                "{\"gte\":[{\"f\":\"card.amount_sum\",\"window\":\"PT1H\"},{\"f\":\"tx.amount\"}]}",
                "{\"points\":8}"));
    var v =
        s.newVector()
            .set("tx.country", "KP")
            .set("tx.mcc", 7995)
            .set("tx.hour", 3)
            .set("tx.amount", 100)
            .set(FeatureKey.of("card.amount_sum", java.time.Duration.ofHours(1)), 100);
    assertThat(s.evaluate(v, Mode.FULL).score()).isEqualTo(15);
    assertThat(s.evaluate(v.set("tx.country", "BR").set("tx.hour", 6), Mode.FULL).score())
        .isEqualTo(10);
  }
}
