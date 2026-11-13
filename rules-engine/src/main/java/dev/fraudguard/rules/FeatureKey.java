package dev.fraudguard.rules;

import java.time.Duration;

/**
 * Uma feature concreta: o nome do catálogo e, nas que têm janela, a janela (ex.:
 * card.count[PT10M]).
 */
public record FeatureKey(String name, Duration window) {

  public static FeatureKey of(String name) {
    return new FeatureKey(name, null);
  }

  public static FeatureKey of(String name, Duration window) {
    return new FeatureKey(name, window);
  }

  @Override
  public String toString() {
    return window == null ? name : name + "[" + window + "]";
  }
}
