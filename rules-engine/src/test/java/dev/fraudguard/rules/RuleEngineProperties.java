package dev.fraudguard.rules;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.rules.Condition.Compare;
import dev.fraudguard.rules.Condition.Op;
import dev.fraudguard.rules.Condition.Operand.FeatureRef;
import dev.fraudguard.rules.Condition.Operand.Literal;
import dev.fraudguard.rules.Evaluation.Mode;
import dev.fraudguard.rules.RuleSetDefinition.Rule;
import dev.fraudguard.rules.RuleSetDefinition.Thresholds;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

/**
 * Propriedades do motor sobre condições e valores gerados aleatoriamente (com desconhecidos). O
 * compilador é comparado com um interpretador de referência ingênuo.
 */
class RuleEngineProperties {

  static final Thresholds T = new Thresholds(400, 700);
  static final List<FeatureRef> NUMBERS =
      List.of(
          new FeatureRef(FeatureKey.of("tx.amount"), FeatureType.NUMBER),
          new FeatureRef(FeatureKey.of("customer.amount_zscore"), FeatureType.NUMBER),
          new FeatureRef(FeatureKey.of("card.count", Duration.ofMinutes(10)), FeatureType.NUMBER),
          new FeatureRef(FeatureKey.of("card.km_from_last"), FeatureType.NUMBER));
  static final List<FeatureRef> BOOLEANS =
      List.of(
          new FeatureRef(FeatureKey.of("device.is_new"), FeatureType.BOOLEAN),
          new FeatureRef(FeatureKey.of("ip.blocked"), FeatureType.BOOLEAN));
  static final List<FeatureRef> STRINGS =
      List.of(
          new FeatureRef(FeatureKey.of("tx.channel"), FeatureType.STRING),
          new FeatureRef(FeatureKey.of("tx.country"), FeatureType.STRING));
  static final List<Double> NUMBER_DOMAIN = List.of(0.0, 1.0, 2.5, 5.0, 10.0, 100.0, 900.0);
  static final List<String> STRING_DOMAIN = List.of("POS", "ATM", "ECOMMERCE", "BR", "US");

  // ---------- geradores ----------

  Arbitrary<Double> numbers() {
    return Arbitraries.of(NUMBER_DOMAIN);
  }

  Arbitrary<Condition> leaf() {
    Arbitrary<Condition> numeric =
        Combinators.combine(
                Arbitraries.of(NUMBERS),
                Arbitraries.of(Op.GT, Op.GTE, Op.LT, Op.LTE, Op.EQ),
                numbers())
            .as((f, op, lit) -> new Compare(op, f, List.of(new Literal(lit))));
    Arbitrary<Condition> featureVsFeature =
        Combinators.combine(
                Arbitraries.of(NUMBERS),
                Arbitraries.of(Op.GT, Op.LTE, Op.EQ),
                Arbitraries.of(NUMBERS))
            .as((a, op, b) -> new Compare(op, a, List.of(b)));
    Arbitrary<Condition> between =
        Combinators.combine(Arbitraries.of(NUMBERS), numbers(), numbers())
            .as(
                (f, x, y) ->
                    new Compare(
                        Op.BETWEEN,
                        f,
                        List.of(new Literal(Math.min(x, y)), new Literal(Math.max(x, y)))));
    Arbitrary<Condition> bool =
        Combinators.combine(Arbitraries.of(BOOLEANS), Arbitraries.of(true, false))
            .as((f, b) -> new Compare(Op.EQ, f, List.of(new Literal(b))));
    Arbitrary<Condition> stringEq =
        Combinators.combine(Arbitraries.of(STRINGS), Arbitraries.of(STRING_DOMAIN))
            .as((f, s) -> new Compare(Op.EQ, f, List.of(new Literal(s))));
    Arbitrary<Condition> stringIn =
        Combinators.combine(
                Arbitraries.of(STRINGS),
                Arbitraries.of(STRING_DOMAIN).set().ofMinSize(1).ofMaxSize(3))
            .as((f, set) -> new Compare(Op.IN, f, List.of(new Literal(List.copyOf(set)))));
    Arbitrary<Condition> numberIn =
        Combinators.combine(Arbitraries.of(NUMBERS), numbers().set().ofMinSize(1).ofMaxSize(3))
            .as((f, set) -> new Compare(Op.IN, f, List.of(new Literal(List.copyOf(set)))));
    return Arbitraries.oneOf(
        numeric, featureVsFeature, between, bool, stringEq, stringIn, numberIn);
  }

  Arbitrary<Condition> condition(int depth) {
    if (depth == 0) {
      return leaf();
    }
    Arbitrary<Condition> sub = Arbitraries.lazy(() -> condition(depth - 1));
    return Arbitraries.frequencyOf(
        Tuple.of(3, leaf()),
        Tuple.of(
            2, sub.list().ofMinSize(1).ofMaxSize(3).map(l -> new Condition.All(List.copyOf(l)))),
        Tuple.of(
            2, sub.list().ofMinSize(1).ofMaxSize(3).map(l -> new Condition.Any(List.copyOf(l)))),
        Tuple.of(1, sub.map(Condition.Not::new)));
  }

  /** Cada feature: valor do domínio ou desconhecida (~25%). */
  Arbitrary<Map<FeatureKey, Object>> values() {
    var all = new ArrayList<Arbitrary<Map.Entry<FeatureKey, Object>>>();
    NUMBERS.forEach(
        f ->
            all.add(
                Arbitraries.frequencyOf(
                        Tuple.of(3, numbers().map(Object.class::cast)),
                        Tuple.of(1, Arbitraries.just(null)))
                    .map(v -> new java.util.AbstractMap.SimpleEntry<>(f.key(), v))));
    BOOLEANS.forEach(
        f ->
            all.add(
                Arbitraries.frequencyOf(
                        Tuple.of(3, Arbitraries.of(true, false).map(Object.class::cast)),
                        Tuple.of(1, Arbitraries.just(null)))
                    .map(v -> new java.util.AbstractMap.SimpleEntry<>(f.key(), v))));
    STRINGS.forEach(
        f ->
            all.add(
                Arbitraries.frequencyOf(
                        Tuple.of(3, Arbitraries.of(STRING_DOMAIN).map(Object.class::cast)),
                        Tuple.of(1, Arbitraries.just(null)))
                    .map(v -> new java.util.AbstractMap.SimpleEntry<>(f.key(), v))));
    return Combinators.combine(all)
        .as(
            entries -> {
              var m = new HashMap<FeatureKey, Object>();
              entries.forEach(e -> m.put(e.getKey(), e.getValue()));
              return m;
            });
  }

  @Provide
  Arbitrary<Condition> conditions() {
    return condition(3);
  }

  @Provide
  Arbitrary<Map<FeatureKey, Object>> featureValues() {
    return values();
  }

  @Provide
  Arbitrary<List<Rule>> ruleSets() {
    return Combinators.combine(
            condition(2),
            Arbitraries.integers().between(0, 400),
            Arbitraries.of(Outcome.class).injectNull(0.7))
        .as((c, p, floor) -> new Rule("r", 0, "", c, p, floor, null, Set.of()))
        .list()
        .ofMinSize(1)
        .ofMaxSize(8)
        .map(
            rules -> {
              var out = new ArrayList<Rule>();
              for (int i = 0; i < rules.size(); i++) {
                var r = rules.get(i);
                out.add(new Rule("r" + i, 0, "", r.when(), r.points(), r.floor(), null, Set.of()));
              }
              return out;
            });
  }

  // ---------- utilidades ----------

  static CompiledRuleSet single(Condition c) {
    return RuleCompiler.compile(
        new RuleSetDefinition(1, T, List.of(new Rule("r", 0, "", c, 100, null, null, Set.of()))));
  }

  static FeatureVector fill(CompiledRuleSet set, Map<FeatureKey, Object> values) {
    var v = set.newVector();
    values.forEach(
        (k, x) -> {
          if (x instanceof Double d) {
            v.set(k, d);
          } else if (x instanceof Boolean b) {
            v.set(k, b);
          } else if (x instanceof String s) {
            v.set(k, s);
          }
        });
    return v;
  }

  static boolean fires(Condition c, Map<FeatureKey, Object> values) {
    var set = single(c);
    return !set.evaluate(fill(set, values), Mode.FULL).hits().isEmpty();
  }

  // ---------- propriedades ----------

  @Property(tries = 2000)
  void compiledEvaluationMatchesTheReferenceInterpreter(
      @ForAll("conditions") Condition c, @ForAll("featureValues") Map<FeatureKey, Object> values) {
    boolean expected = ReferenceInterpreter.eval(c, values).orElse(false);
    assertThat(fires(c, values)).isEqualTo(expected);
  }

  @Property(tries = 1000)
  void doubleNegationIsIdentityAndUnknownNeverFiresUnderNegation(
      @ForAll("conditions") Condition c, @ForAll("featureValues") Map<FeatureKey, Object> values) {
    assertThat(fires(new Condition.Not(new Condition.Not(c)), values)).isEqualTo(fires(c, values));
    if (ReferenceInterpreter.eval(c, values).isEmpty()) {
      assertThat(fires(new Condition.Not(c), values)).as("not(desconhecido) não dispara").isFalse();
    }
  }

  @Property(tries = 1000)
  void deMorganHolds(
      @ForAll("conditions") Condition a,
      @ForAll("conditions") Condition b,
      @ForAll("featureValues") Map<FeatureKey, Object> values) {
    Condition left = new Condition.Not(new Condition.All(List.of(a, b)));
    Condition right = new Condition.Any(List.of(new Condition.Not(a), new Condition.Not(b)));
    assertThat(fires(left, values)).isEqualTo(fires(right, values));
  }

  @Property(tries = 1000)
  void evaluationIsDeterministicAndScoreIsBounded(
      @ForAll("ruleSets") List<Rule> rules,
      @ForAll("featureValues") Map<FeatureKey, Object> values) {
    var set = RuleCompiler.compile(new RuleSetDefinition(1, T, rules));
    var v = fill(set, values);
    var first = set.evaluate(v, Mode.FULL);
    assertThat(set.evaluate(v, Mode.FULL)).isEqualTo(first);
    assertThat(first.score()).isBetween(0, 1000);
    Outcome byScore =
        first.score() >= T.deny()
            ? Outcome.DENY
            : first.score() >= T.review() ? Outcome.REVIEW : Outcome.APPROVE;
    assertThat(first.outcome()).isGreaterThanOrEqualTo(byScore);
  }

  @Property(tries = 1000)
  void addingAFiringRuleNeverLowersScoreOrOutcome(
      @ForAll("ruleSets") List<Rule> rules,
      @ForAll("featureValues") Map<FeatureKey, Object> values,
      @ForAll("conditions") Condition extra) {
    var base = RuleCompiler.compile(new RuleSetDefinition(1, T, rules));
    var more = new ArrayList<>(rules);
    more.add(new Rule("extra", 0, "", extra, 250, Outcome.REVIEW, null, Set.of()));
    var bigger = RuleCompiler.compile(new RuleSetDefinition(1, T, more));
    var before = base.evaluate(fill(base, values), Mode.FULL);
    var after = bigger.evaluate(fill(bigger, values), Mode.FULL);
    assertThat(after.score()).isGreaterThanOrEqualTo(before.score());
    assertThat(after.outcome()).isGreaterThanOrEqualTo(before.outcome());
  }

  @Property(tries = 1000)
  void statelessModeIsASubsetOfFullAndNeverApproves(
      @ForAll("ruleSets") List<Rule> rules,
      @ForAll("featureValues") Map<FeatureKey, Object> values) {
    var set = RuleCompiler.compile(new RuleSetDefinition(1, T, rules));
    var v = fill(set, values);
    var full = set.evaluate(v, Mode.FULL);
    var degraded = set.evaluate(v, Mode.STATELESS);
    assertThat(full.hits()).containsAll(degraded.hits());
    assertThat(degraded.outcome()).isGreaterThanOrEqualTo(Outcome.REVIEW);
    assertThat(degraded.degraded()).isTrue();
  }
}
