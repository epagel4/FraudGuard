package dev.fraudguard.rules;

import java.util.List;

/** AST da condição de uma regra, já validada (tipos e aridade conferidos no parser). */
public sealed interface Condition {

  enum Op {
    GT,
    GTE,
    LT,
    LTE,
    EQ,
    IN,
    BETWEEN
  }

  record All(List<Condition> items) implements Condition {}

  record Any(List<Condition> items) implements Condition {}

  record Not(Condition item) implements Condition {}

  /** {@code left} é sempre uma feature; {@code right} são literais ou outra feature. */
  record Compare(Op op, Operand.FeatureRef left, List<Operand> right) implements Condition {}

  sealed interface Operand {
    record FeatureRef(FeatureKey key, FeatureType type) implements Operand {}

    /** Double, Boolean, String, ou lista homogênea de Double/String (para {@code in}). */
    record Literal(Object value) implements Operand {}
  }
}
