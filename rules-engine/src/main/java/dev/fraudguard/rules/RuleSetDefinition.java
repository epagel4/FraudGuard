package dev.fraudguard.rules;

import java.util.List;
import java.util.Set;

/** Rule set como lido do JSON e validado; ainda não compilado. */
public record RuleSetDefinition(long version, Thresholds thresholds, List<Rule> rules) {

  /** Score mínimo para REVIEW e para DENY (0 < review < deny ≤ 1000). */
  public record Thresholds(int review, int deny) {}

  /**
   * @param version versão da regra atribuída pelo servidor (0 quando ainda não persistida)
   * @param floor decisão mínima quando a regra dispara (null = só soma pontos)
   * @param requires dependências declaradas; o motor também infere "redis" pelas features usadas
   */
  public record Rule(
      String id,
      int version,
      String description,
      Condition when,
      int points,
      Outcome floor,
      String reason,
      Set<String> requires) {}
}
