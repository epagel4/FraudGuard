package dev.fraudguard.rules;

import dev.fraudguard.rules.Evaluation.Hit;
import dev.fraudguard.rules.Evaluation.Mode;
import dev.fraudguard.rules.RuleSetDefinition.Thresholds;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rule set pronto para avaliar: imutável e thread-safe. A troca de versão em produção é a troca de
 * uma referência para outro objeto destes (Fase 9).
 */
public final class CompiledRuleSet {

  private static final Comparator<Hit> HIT_ORDER =
      Comparator.comparingInt(Hit::points).reversed().thenComparing(Hit::ruleId);

  record CompiledRule(
      String id,
      int version,
      Cond condition,
      int points,
      Outcome floor,
      boolean stateful,
      List<Templates.Part> reason) {}

  private final long version;
  private final Thresholds thresholds;
  private final CompiledRule[] rules;
  private final Map<FeatureKey, Integer> numberSlots;
  private final Map<FeatureKey, Integer> stringSlots;

  CompiledRuleSet(
      long version,
      Thresholds thresholds,
      List<CompiledRule> rules,
      Map<FeatureKey, Integer> numberSlots,
      Map<FeatureKey, Integer> stringSlots) {
    this.version = version;
    this.thresholds = thresholds;
    this.rules = rules.toArray(CompiledRule[]::new);
    this.numberSlots = Map.copyOf(numberSlots);
    this.stringSlots = Map.copyOf(stringSlots);
  }

  public long version() {
    return version;
  }

  /** Features que alguma regra usa: o decision-service só busca estas no Redis. */
  public Set<FeatureKey> requiredFeatures() {
    var all = new java.util.HashSet<FeatureKey>(numberSlots.keySet());
    all.addAll(stringSlots.keySet());
    return Set.copyOf(all);
  }

  public FeatureVector newVector() {
    return new FeatureVector(numberSlots, stringSlots);
  }

  public Evaluation evaluate(FeatureVector v, Mode mode) {
    boolean stateless = mode == Mode.STATELESS;
    int score = 0;
    Outcome floor = stateless ? Outcome.REVIEW : Outcome.APPROVE;
    List<Hit> hits = null;
    for (CompiledRule r : rules) {
      if (stateless && r.stateful()) {
        continue;
      }
      if (r.condition().eval(v) == Cond.TRUE) {
        score += r.points();
        if (r.floor() != null) {
          floor = floor.atLeast(r.floor());
        }
        if (hits == null) {
          hits = new ArrayList<>(4);
        }
        hits.add(new Hit(r.id(), r.version(), r.points(), render(r.reason(), v)));
      }
    }
    score = Math.min(score, RuleParser.MAX_POINTS);
    Outcome byScore =
        score >= thresholds.deny()
            ? Outcome.DENY
            : score >= thresholds.review() ? Outcome.REVIEW : Outcome.APPROVE;
    if (hits == null) {
      return new Evaluation(byScore.atLeast(floor), score, List.of(), stateless, version);
    }
    hits.sort(HIT_ORDER);
    return new Evaluation(byScore.atLeast(floor), score, List.copyOf(hits), stateless, version);
  }

  private String render(List<Templates.Part> parts, FeatureVector v) {
    if (parts.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder(64);
    for (Templates.Part p : parts) {
      switch (p) {
        case Templates.Text t -> sb.append(t.value());
        case Templates.Ref ref -> {
          if (ref.type() == FeatureType.STRING) {
            String s = v.strings[stringSlots.get(ref.key())];
            sb.append(s == null ? "?" : s);
          } else {
            double d = v.numbers[numberSlots.get(ref.key())];
            sb.append(format(d, ref.type()));
          }
        }
      }
    }
    return sb.toString();
  }

  private static String format(double d, FeatureType type) {
    if (Double.isNaN(d)) {
      return "?";
    }
    if (type == FeatureType.BOOLEAN) {
      return d != 0 ? "sim" : "não";
    }
    if (d == Math.rint(d) && Math.abs(d) < 1e15) {
      return Long.toString((long) d);
    }
    return String.format(java.util.Locale.ROOT, "%.1f", d);
  }
}
