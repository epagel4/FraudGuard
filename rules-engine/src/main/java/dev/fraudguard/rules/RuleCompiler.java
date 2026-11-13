package dev.fraudguard.rules;

import dev.fraudguard.rules.CompiledRuleSet.CompiledRule;
import dev.fraudguard.rules.Condition.Op;
import dev.fraudguard.rules.Condition.Operand;
import dev.fraudguard.rules.Condition.Operand.FeatureRef;
import dev.fraudguard.rules.Condition.Operand.Literal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AST → {@link Cond}: cada feature vira um índice fixo de array e cada literal fica capturado na
 * closure. Por construção, avaliar uma condição não faz lookup em Map, reflexão nem boxing. Custo e
 * alocação por avaliação são medidos na Fase 7 (JMH com {@code -prof gc}), não afirmados aqui.
 */
public final class RuleCompiler {

  private final Map<FeatureKey, Integer> numberSlots = new LinkedHashMap<>();
  private final Map<FeatureKey, Integer> stringSlots = new LinkedHashMap<>();

  private RuleCompiler() {}

  public static CompiledRuleSet compile(RuleSetDefinition def) {
    var c = new RuleCompiler();
    var rules = new ArrayList<CompiledRule>();
    for (var r : def.rules()) {
      var reason = Templates.parse(r.reason(), r.when());
      reason.forEach(
          p -> {
            if (p instanceof Templates.Ref ref) {
              c.slot(ref.key(), ref.type());
            }
          });
      boolean stateful =
          r.requires().contains("redis")
              || Templates.featuresOf(r.when()).stream().anyMatch(RuleCompiler::isStateful);
      rules.add(
          new CompiledRule(
              r.id(), r.version(), c.compile(r.when()), r.points(), r.floor(), stateful, reason));
    }
    return new CompiledRuleSet(
        def.version(), def.thresholds(), rules, c.numberSlots, c.stringSlots);
  }

  /** Atalho: parse + compile. */
  public static CompiledRuleSet compile(String ruleSetJson) {
    return compile(RuleParser.parseRuleSet(ruleSetJson));
  }

  private static boolean isStateful(FeatureKey k) {
    return FeatureCatalog.find(k.name()).orElseThrow().stateful();
  }

  private int slot(FeatureKey key, FeatureType type) {
    var slots = type == FeatureType.STRING ? stringSlots : numberSlots;
    return slots.computeIfAbsent(key, k -> slots.size());
  }

  private Cond compile(Condition c) {
    return switch (c) {
      case Condition.All all -> {
        Cond[] items = all.items().stream().map(this::compile).toArray(Cond[]::new);
        yield v -> {
          int result = Cond.TRUE;
          for (Cond i : items) {
            int t = i.eval(v);
            if (t == Cond.FALSE) {
              return Cond.FALSE;
            }
            if (t == Cond.UNKNOWN) {
              result = Cond.UNKNOWN;
            }
          }
          return result;
        };
      }
      case Condition.Any any -> {
        Cond[] items = any.items().stream().map(this::compile).toArray(Cond[]::new);
        yield v -> {
          int result = Cond.FALSE;
          for (Cond i : items) {
            int t = i.eval(v);
            if (t == Cond.TRUE) {
              return Cond.TRUE;
            }
            if (t == Cond.UNKNOWN) {
              result = Cond.UNKNOWN;
            }
          }
          return result;
        };
      }
      case Condition.Not not -> {
        Cond inner = compile(not.item());
        yield v -> Cond.not(inner.eval(v));
      }
      case Condition.Compare cmp -> compare(cmp);
    };
  }

  private Cond compare(Condition.Compare cmp) {
    FeatureRef left = cmp.left();
    int a = slot(left.key(), left.type());
    Operand right = cmp.right().getFirst();
    if (left.type() == FeatureType.STRING) {
      if (cmp.op() == Op.IN) {
        @SuppressWarnings("unchecked")
        Set<String> set = Set.copyOf((List<String>) ((Literal) right).value());
        return v ->
            v.strings[a] == null
                ? Cond.UNKNOWN
                : set.contains(v.strings[a]) ? Cond.TRUE : Cond.FALSE;
      }
      if (right instanceof FeatureRef f) {
        int b = slot(f.key(), f.type());
        return v ->
            v.strings[a] == null || v.strings[b] == null
                ? Cond.UNKNOWN
                : v.strings[a].equals(v.strings[b]) ? Cond.TRUE : Cond.FALSE;
      }
      String lit = (String) ((Literal) right).value();
      return v ->
          v.strings[a] == null ? Cond.UNKNOWN : lit.equals(v.strings[a]) ? Cond.TRUE : Cond.FALSE;
    }
    // NUMBER e BOOLEAN (0/1) no array numérico; NaN = desconhecido
    return switch (cmp.op()) {
      case IN -> {
        double[] sorted =
            ((List<?>) ((Literal) right).value())
                .stream().mapToDouble(o -> (Double) o).sorted().toArray();
        yield v ->
            Double.isNaN(v.numbers[a])
                ? Cond.UNKNOWN
                : Arrays.binarySearch(sorted, v.numbers[a]) >= 0 ? Cond.TRUE : Cond.FALSE;
      }
      case BETWEEN -> {
        double lo = (Double) ((Literal) cmp.right().get(0)).value();
        double hi = (Double) ((Literal) cmp.right().get(1)).value();
        yield v -> {
          double x = v.numbers[a];
          return Double.isNaN(x) ? Cond.UNKNOWN : x >= lo && x <= hi ? Cond.TRUE : Cond.FALSE;
        };
      }
      default -> {
        if (right instanceof FeatureRef f) {
          int b = slot(f.key(), f.type());
          Op op = cmp.op();
          yield v -> numeric(op, v.numbers[a], v.numbers[b]);
        }
        double lit =
            right instanceof Literal l && l.value() instanceof Boolean bool
                ? (bool ? 1.0 : 0.0)
                : (Double) ((Literal) right).value();
        yield switch (cmp.op()) {
          case GT ->
              v ->
                  Double.isNaN(v.numbers[a])
                      ? Cond.UNKNOWN
                      : v.numbers[a] > lit ? Cond.TRUE : Cond.FALSE;
          case GTE ->
              v ->
                  Double.isNaN(v.numbers[a])
                      ? Cond.UNKNOWN
                      : v.numbers[a] >= lit ? Cond.TRUE : Cond.FALSE;
          case LT ->
              v ->
                  Double.isNaN(v.numbers[a])
                      ? Cond.UNKNOWN
                      : v.numbers[a] < lit ? Cond.TRUE : Cond.FALSE;
          case LTE ->
              v ->
                  Double.isNaN(v.numbers[a])
                      ? Cond.UNKNOWN
                      : v.numbers[a] <= lit ? Cond.TRUE : Cond.FALSE;
          case EQ ->
              v ->
                  Double.isNaN(v.numbers[a])
                      ? Cond.UNKNOWN
                      : v.numbers[a] == lit ? Cond.TRUE : Cond.FALSE;
          default -> throw new IllegalStateException(cmp.op().name());
        };
      }
    };
  }

  private static int numeric(Op op, double x, double y) {
    if (Double.isNaN(x) || Double.isNaN(y)) {
      return Cond.UNKNOWN;
    }
    boolean r =
        switch (op) {
          case GT -> x > y;
          case GTE -> x >= y;
          case LT -> x < y;
          case LTE -> x <= y;
          case EQ -> x == y;
          default -> throw new IllegalStateException(op.name());
        };
    return r ? Cond.TRUE : Cond.FALSE;
  }
}
