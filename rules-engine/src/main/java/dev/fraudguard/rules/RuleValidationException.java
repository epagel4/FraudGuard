package dev.fraudguard.rules;

import java.util.List;
import java.util.stream.Collectors;

/** Todos os problemas encontrados de uma vez, cada um com o caminho JSON exato. */
public class RuleValidationException extends RuntimeException {

  public record Problem(String path, String message) {
    @Override
    public String toString() {
      return path + ": " + message;
    }
  }

  private final List<Problem> problems;

  public RuleValidationException(List<Problem> problems) {
    super(problems.stream().map(Problem::toString).collect(Collectors.joining("; ")));
    this.problems = List.copyOf(problems);
  }

  public List<Problem> problems() {
    return problems;
  }
}
