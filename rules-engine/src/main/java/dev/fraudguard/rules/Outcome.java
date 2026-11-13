package dev.fraudguard.rules;

/** Ordem importa: a decisão final é o máximo entre a decisão pelo score e os pisos das regras. */
public enum Outcome {
  APPROVE,
  REVIEW,
  DENY;

  public Outcome atLeast(Outcome floor) {
    return floor.compareTo(this) > 0 ? floor : this;
  }
}
