package dev.fraudguard.rules;

import java.util.Arrays;
import java.util.Map;

/**
 * Valores das features de UMA avaliação, em arrays indexados pelo layout do rule set compilado.
 * Feature não preenchida = desconhecida (NaN / null). Reutilizável com {@link #clear()}; não é
 * thread-safe (um vetor por requisição).
 *
 * <p>Features que o rule set não usa são ignoradas: quem chama pode preencher tudo o que calculou.
 */
public final class FeatureVector {

  final double[] numbers;
  final String[] strings;
  private final Map<FeatureKey, Integer> numberSlots;
  private final Map<FeatureKey, Integer> stringSlots;

  FeatureVector(Map<FeatureKey, Integer> numberSlots, Map<FeatureKey, Integer> stringSlots) {
    this.numberSlots = numberSlots;
    this.stringSlots = stringSlots;
    this.numbers = new double[numberSlots.size()];
    this.strings = new String[stringSlots.size()];
    clear();
  }

  public FeatureVector clear() {
    Arrays.fill(numbers, Double.NaN);
    Arrays.fill(strings, null);
    return this;
  }

  public FeatureVector set(FeatureKey key, double value) {
    Integer slot = numberSlots.get(key);
    if (slot != null) {
      numbers[slot] = value;
    }
    return this;
  }

  public FeatureVector set(String name, double value) {
    return set(FeatureKey.of(name), value);
  }

  public FeatureVector set(FeatureKey key, boolean value) {
    return set(key, value ? 1.0 : 0.0);
  }

  public FeatureVector set(String name, boolean value) {
    return set(FeatureKey.of(name), value);
  }

  public FeatureVector set(FeatureKey key, String value) {
    Integer slot = stringSlots.get(key);
    if (slot != null) {
      strings[slot] = value;
    }
    return this;
  }

  public FeatureVector set(String name, String value) {
    return set(FeatureKey.of(name), value);
  }
}
