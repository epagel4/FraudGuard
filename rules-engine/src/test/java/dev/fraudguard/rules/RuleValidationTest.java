package dev.fraudguard.rules;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Regras inválidas são recusadas no cadastro, com o caminho JSON exato do problema. */
class RuleValidationTest {

  private static final String OK_WHEN = "{\"gt\":[{\"f\":\"tx.amount\"},{\"v\":100}]}";

  private static String rule(String when, String then) {
    return "{\"id\":\"r1\",\"when\":" + when + ",\"then\":" + then + "}";
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          feature desconhecida          | {"gt":[{"f":"tx.amout"},{"v":1}]}                         | $.when.gt[0].f         | feature desconhecida
          gt sobre texto                | {"gt":[{"f":"tx.country"},{"v":1}]}                       | $.when.gt              | tipos incompatíveis
          eq de tipos diferentes        | {"eq":[{"f":"device.is_new"},{"v":"sim"}]}                | $.when.eq              | tipos incompatíveis
          janela ausente                | {"gt":[{"f":"card.count"},{"v":5}]}                       | $.when.gt[0]           | exige "window"
          janela grande demais          | {"gt":[{"f":"card.count","window":"PT48H"},{"v":5}]}      | $.when.gt[0].window    | janela entre
          janela inválida               | {"gt":[{"f":"card.count","window":"10min"},{"v":5}]}      | $.when.gt[0].window    | ISO-8601
          janela onde não cabe          | {"gt":[{"f":"tx.amount","window":"PT5M"},{"v":5}]}        | $.when.gt[0].window    | não tem janela
          literal à esquerda            | {"gt":[{"v":5},{"f":"tx.amount"}]}                        | $.when.gt[0]           | primeiro operando deve ser uma feature
          aridade errada                | {"gt":[{"f":"tx.amount"}]}                                | $.when.gt              | recebe 2 operandos
          between invertido             | {"between":[{"f":"tx.amount"},{"v":10},{"v":1}]}          | $.when.between         | mínimo ≤ máximo
          in com lista mista            | {"in":[{"f":"tx.channel"},{"v":["POS",1]}]}               | $.when.in[1].v         | só de números ou só de textos
          in com lista vazia            | {"in":[{"f":"tx.channel"},{"v":[]}]}                      | $.when.in[1].v         | valor deve ser
          operador desconhecido         | {"xor":[]}                                                | $.when.xor             | operador desconhecido
          all vazio                     | {"all":[]}                                                | $.when.all             | lista não vazia
          dois operadores no mesmo nó   | {"gt":[{"f":"tx.amount"},{"v":1}],"lt":[{"f":"tx.amount"},{"v":9}]} | $.when    | exatamente um operador
          erro aninhado                 | {"all":[{"gt":[{"f":"tx.amount"},{"v":1}]},{"not":{"eq":[{"f":"ip.blocked"},{"v":1}]}}]} | $.when.all[1].not.eq | tipos incompatíveis
          """)
  void rejectsInvalidConditions(String name, String when, String path, String message) {
    assertThatThrownBy(() -> RuleParser.parseRule(rule(when, "{\"points\":10}")))
        .isInstanceOf(RuleValidationException.class)
        .satisfies(
            e ->
                assertThat(((RuleValidationException) e).problems())
                    .anySatisfy(
                        p -> {
                          assertThat(p.path()).isEqualTo(path);
                          assertThat(p.message()).contains(message);
                        }));
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
          pontos negativos              | {"points":-1}                                  | $.then.points  | entre 0 e 1000
          pontos acima do teto          | {"points":1001}                                | $.then.points  | entre 0 e 1000
          outcome inválido              | {"points":1,"outcome":"BLOCK"}                 | $.then.outcome | APPROVE, REVIEW ou DENY
          motivo com feature errada     | {"points":1,"reason":"valor {tx.amout}"}       | $.then.reason  | feature desconhecida
          """)
  void rejectsInvalidActions(String name, String then, String path, String message) {
    assertThatThrownBy(() -> RuleParser.parseRule(rule(OK_WHEN, then)))
        .isInstanceOfSatisfying(
            RuleValidationException.class,
            e ->
                assertThat(e.problems())
                    .anySatisfy(
                        p -> {
                          assertThat(p.path()).isEqualTo(path);
                          assertThat(p.message()).contains(message);
                        }));
  }

  @Test
  void ambiguousWindowInReasonMustBeExplicit() {
    String when =
        "{\"any\":[{\"gt\":[{\"f\":\"card.count\",\"window\":\"PT1M\"},{\"v\":2}]},{\"gt\":[{\"f\":\"card.count\",\"window\":\"PT1H\"},{\"v\":20}]}]}";
    assertThatThrownBy(
            () -> RuleParser.parseRule(rule(when, "{\"points\":1,\"reason\":\"{card.count}\"}")))
        .hasMessageContaining("ambíguo");
    var ok =
        RuleParser.parseRule(
            rule(when, "{\"points\":1,\"reason\":\"{card.count[PT1H]} na última hora\"}"));
    assertThat(ok.reason()).contains("PT1H");
  }

  @Test
  void reportsEveryProblemAtOnce() {
    String json =
        "{\"id\":\"X Y\",\"when\":{\"gt\":[{\"f\":\"nope\"},{\"v\":1}]},\"then\":{\"points\":5000}}";
    assertThatThrownBy(() -> RuleParser.parseRule(json))
        .isInstanceOfSatisfying(
            RuleValidationException.class,
            e ->
                assertThat(e.problems())
                    .extracting(RuleValidationException.Problem::path)
                    .containsExactly("$.id", "$.when.gt[0].f", "$.then.points"));
  }

  @Test
  void limitsDepthAndSizeSoEvaluationCostIsBounded() {
    String deep = OK_WHEN;
    for (int i = 0; i < 9; i++) {
      deep = "{\"not\":" + deep + "}";
    }
    String finalDeep = deep;
    assertThatThrownBy(() -> RuleParser.parseRule(rule(finalDeep, "{\"points\":1}")))
        .hasMessageContaining("profundidade acima de 8");

    String wide =
        "{\"any\":[" + String.join(",", java.util.Collections.nCopies(70, OK_WHEN)) + "]}";
    assertThatThrownBy(() -> RuleParser.parseRule(rule(wide, "{\"points\":1}")))
        .hasMessageContaining("no máximo 64 nós");
  }

  @Test
  void ruleSetLevelChecks() {
    String r = rule(OK_WHEN, "{\"points\":1}");
    assertThatThrownBy(
            () ->
                RuleParser.parseRuleSet(
                    "{\"thresholds\":{\"review\":700,\"deny\":400},\"rules\":["
                        + r
                        + ","
                        + r
                        + "]}"))
        .isInstanceOfSatisfying(
            RuleValidationException.class,
            e ->
                assertThat(e.problems())
                    .extracting(RuleValidationException.Problem::path)
                    .containsExactly("$.thresholds", "$.rules[1].id"));
    assertThatThrownBy(() -> RuleParser.parseRuleSet("{not json"))
        .hasMessageContaining("JSON inválido");
  }
}
