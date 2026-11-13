package dev.fraudguard.decision;

import dev.fraudguard.rules.CompiledRuleSet;
import dev.fraudguard.rules.FeatureKey;
import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;

/**
 * O que buscar no Redis para um rule set: só as features que as regras ativas usam. Calculado uma
 * vez por versão do rule set, nunca por requisição.
 */
record FeaturePlan(long[] windowsMs, boolean geo, boolean flag, boolean profile, boolean device) {

  /** União das features de todos os rule sets avaliados (ativo e shadow). */
  static FeaturePlan of(CompiledRuleSet... sets) {
    Set<FeatureKey> f = new java.util.HashSet<>();
    for (CompiledRuleSet rs : sets) if (rs != null) f.addAll(rs.requiredFeatures());
    var windows = new TreeSet<Long>();
    boolean geo = false, flag = false, profile = false, device = false;
    for (FeatureKey k : f) {
      switch (k.name()) {
        case "card.count", "card.amount_sum" -> windows.add(k.window().toMillis());
        case "card.geo_speed_kmh", "card.km_from_last", "card.minutes_since_last" -> geo = true;
        case "card.flagged" -> flag = true;
        case "customer.amount_zscore", "customer.tx_count" -> profile = true;
        case "device.is_new" -> device = true;
        default -> {}
      }
    }
    long[] w = windows.stream().mapToLong(Long::longValue).toArray();
    // o script do cartão roda sempre (registra a transação mesmo sem janelas): uma regra nova de
    // velocidade, ativada sem restart (Fase 9), já começa com histórico
    return new FeaturePlan(w, geo, flag, profile, device);
  }

  long maxWindowMs() {
    // guarda pelo menos 1 h de histórico mesmo que nenhuma regra peça janela
    return Math.max(
        windowsMs.length == 0 ? 0 : windowsMs[windowsMs.length - 1],
        Duration.ofHours(1).toMillis());
  }
}
