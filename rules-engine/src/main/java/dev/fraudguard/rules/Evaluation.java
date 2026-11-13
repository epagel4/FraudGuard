package dev.fraudguard.rules;

import java.util.List;

/**
 * Resultado de uma avaliação.
 *
 * @param hits regras que dispararam, por pontos (desc) e id
 * @param degraded avaliado sem estado (regras com estado puladas; decisão mínima REVIEW)
 */
public record Evaluation(
    Outcome outcome, int score, List<Hit> hits, boolean degraded, long ruleSetVersion) {

  public record Hit(String ruleId, int ruleVersion, int points, String message) {}

  public enum Mode {
    /** Todas as regras. */
    FULL,
    /** Sem Redis: só regras sem estado, decisão mínima REVIEW. */
    STATELESS
  }
}
