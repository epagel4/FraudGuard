package dev.fraudguard.decision;

import dev.fraudguard.rules.FeatureKey;
import dev.fraudguard.rules.FeatureVector;

/**
 * Escreve cada feature buscada no vetor do rule set ativo e, se houver, no do shadow (layouts
 * diferentes, mesmos valores). Assim o shadow é avaliado com exatamente o mesmo estado, sem uma
 * segunda ida ao Redis.
 */
final class Features {

  private final FeatureVector active;
  private final FeatureVector shadow;

  Features(FeatureVector active, FeatureVector shadow) {
    this.active = active;
    this.shadow = shadow;
  }

  Features set(String name, double value) {
    return set(FeatureKey.of(name), value);
  }

  Features set(FeatureKey key, double value) {
    active.set(key, value);
    if (shadow != null) shadow.set(key, value);
    return this;
  }

  Features set(String name, boolean value) {
    return set(FeatureKey.of(name), value ? 1.0 : 0.0);
  }

  Features set(String name, String value) {
    active.set(name, value);
    if (shadow != null) shadow.set(name, value);
    return this;
  }
}
