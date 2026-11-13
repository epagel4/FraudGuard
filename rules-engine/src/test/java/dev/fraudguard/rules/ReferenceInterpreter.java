package dev.fraudguard.rules;

import dev.fraudguard.rules.Condition.Operand;
import dev.fraudguard.rules.Condition.Operand.FeatureRef;
import dev.fraudguard.rules.Condition.Operand.Literal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Oráculo dos testes de propriedade: interpreta a AST da forma mais direta possível, sobre um Map,
 * com Optional para "desconhecido". Sem otimização nenhuma, para ser obviamente correto.
 */
final class ReferenceInterpreter {

  /** empty = desconhecido. */
  static Optional<Boolean> eval(Condition c, Map<FeatureKey, Object> values) {
    return switch (c) {
      case Condition.All all -> {
        boolean unknown = false;
        for (Condition i : all.items()) {
          var r = eval(i, values);
          if (r.isPresent() && !r.get()) {
            yield Optional.of(false);
          }
          unknown |= r.isEmpty();
        }
        yield unknown ? Optional.empty() : Optional.of(true);
      }
      case Condition.Any any -> {
        boolean unknown = false;
        for (Condition i : any.items()) {
          var r = eval(i, values);
          if (r.isPresent() && r.get()) {
            yield Optional.of(true);
          }
          unknown |= r.isEmpty();
        }
        yield unknown ? Optional.empty() : Optional.of(false);
      }
      case Condition.Not not -> eval(not.item(), values).map(b -> !b);
      case Condition.Compare cmp -> compare(cmp, values);
    };
  }

  private static Optional<Boolean> compare(Condition.Compare cmp, Map<FeatureKey, Object> values) {
    Object left = values.get(cmp.left().key());
    List<Object> rights = cmp.right().stream().map(o -> value(o, values)).toList();
    if (left == null || rights.contains(null)) {
      return Optional.empty();
    }
    return Optional.of(
        switch (cmp.op()) {
          case GT -> num(left) > num(rights.get(0));
          case GTE -> num(left) >= num(rights.get(0));
          case LT -> num(left) < num(rights.get(0));
          case LTE -> num(left) <= num(rights.get(0));
          case EQ ->
              left instanceof String ? left.equals(rights.get(0)) : num(left) == num(rights.get(0));
          case IN ->
              ((List<?>) rights.get(0))
                  .stream()
                      .anyMatch(x -> left instanceof String ? left.equals(x) : num(left) == num(x));
          case BETWEEN -> num(left) >= num(rights.get(0)) && num(left) <= num(rights.get(1));
        });
  }

  private static Object value(Operand o, Map<FeatureKey, Object> values) {
    return o instanceof FeatureRef f ? values.get(f.key()) : ((Literal) o).value();
  }

  private static double num(Object o) {
    return o instanceof Boolean b ? (b ? 1 : 0) : ((Number) o).doubleValue();
  }
}
