package dev.fraudguard.rules;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Catálogo fechado: uma regra só pode referenciar estas features. É o que torna a avaliação segura
 * (não há código arbitrário) e o custo previsível.
 *
 * @param stateful depende de estado (Redis/perfil): a regra é pulada no modo degradado
 * @param windowed exige uma janela ({@code "window": "PT10M"})
 */
public final class FeatureCatalog {

  public record Feature(String name, FeatureType type, boolean stateful, boolean windowed) {}

  public static final Duration MIN_WINDOW = Duration.ofMinutes(1);
  public static final Duration MAX_WINDOW = Duration.ofHours(24);

  private static final Map<String, Feature> FEATURES =
      Stream.of(
              // da própria transação: sempre disponíveis
              new Feature("tx.amount", FeatureType.NUMBER, false, false),
              new Feature("tx.mcc", FeatureType.NUMBER, false, false),
              new Feature("tx.hour", FeatureType.NUMBER, false, false),
              new Feature("tx.country", FeatureType.STRING, false, false),
              new Feature("tx.channel", FeatureType.STRING, false, false),
              // listas de bloqueio espelhadas em memória: disponíveis mesmo sem Redis
              new Feature("device.blocked", FeatureType.BOOLEAN, false, false),
              new Feature("ip.blocked", FeatureType.BOOLEAN, false, false),
              // contadores quentes do cartão (Redis, incluem a transação atual)
              new Feature("card.count", FeatureType.NUMBER, true, true),
              new Feature("card.amount_sum", FeatureType.NUMBER, true, true),
              new Feature("card.geo_speed_kmh", FeatureType.NUMBER, true, false),
              new Feature("card.km_from_last", FeatureType.NUMBER, true, false),
              new Feature("card.minutes_since_last", FeatureType.NUMBER, true, false),
              new Feature("card.flagged", FeatureType.BOOLEAN, true, false),
              // perfil do cliente (Kafka Streams → Redis)
              new Feature("customer.amount_zscore", FeatureType.NUMBER, true, false),
              new Feature("customer.tx_count", FeatureType.NUMBER, true, false),
              new Feature("device.is_new", FeatureType.BOOLEAN, true, false))
          .collect(Collectors.toUnmodifiableMap(Feature::name, f -> f));

  private FeatureCatalog() {}

  public static Optional<Feature> find(String name) {
    return Optional.ofNullable(FEATURES.get(name));
  }

  public static Map<String, Feature> all() {
    return FEATURES;
  }
}
