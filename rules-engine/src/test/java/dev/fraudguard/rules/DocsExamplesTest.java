package dev.fraudguard.rules;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.rules.Evaluation.Mode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Os exemplos de docs/rules-format.md são lidos do próprio Markdown: doc inválida quebra o build.
 */
class DocsExamplesTest {

  static List<String> rules;
  static CompiledRuleSet set;
  static final FeatureKey COUNT_10M = FeatureKey.of("card.count", Duration.ofMinutes(10));

  @BeforeAll
  static void load() throws Exception {
    String md =
        Files.readString(
            Path.of(System.getProperty("fraudguard.repoRoot"), "docs", "rules-format.md"));
    rules =
        Pattern.compile("```json\\n(.*?)```", Pattern.DOTALL)
            .matcher(md)
            .results()
            .map(m -> m.group(1))
            .filter(j -> j.contains("\"when\""))
            .toList();
    set =
        RuleCompiler.compile(
            "{\"version\":1,\"thresholds\":{\"review\":400,\"deny\":700},\"rules\":["
                + String.join(",", rules)
                + "]}");
  }

  private Evaluation eval(FeatureVector v) {
    return set.evaluate(v, Mode.FULL);
  }

  @Test
  void documentationHasThreeValidExamples() {
    assertThat(rules).hasSize(3);
    rules.forEach(RuleParser::parseRule);
    assertThat(set.requiredFeatures())
        .contains(COUNT_10M, FeatureKey.of("card.geo_speed_kmh"), FeatureKey.of("device.is_new"));
  }

  @Test
  void velocityFiresAboveFiveInTenMinutes() {
    assertThat(eval(set.newVector().set(COUNT_10M, 5)).hits()).isEmpty();
    var e = eval(set.newVector().set(COUNT_10M, 6));
    assertThat(e.hits())
        .singleElement()
        .satisfies(
            h -> {
              assertThat(h.ruleId()).isEqualTo("velocity-card-10m");
              assertThat(h.message()).isEqualTo("6 transações do cartão em 10 min");
            });
    assertThat(e.score()).isEqualTo(350);
    assertThat(e.outcome()).isEqualTo(Outcome.APPROVE);
  }

  @Test
  void impossibleTravelForcesAtLeastReview() {
    var v =
        set.newVector()
            .set("card.geo_speed_kmh", 4200)
            .set("card.km_from_last", 7000)
            .set("card.minutes_since_last", 100)
            .set("tx.channel", "POS");
    var e = eval(v);
    assertThat(e.outcome()).isEqualTo(Outcome.REVIEW);
    assertThat(e.hits().getFirst().message()).isEqualTo("7000 km em 100 min (4200 km/h)");
    // e-commerce não tem localização física confiável
    assertThat(eval(v.set("tx.channel", "ECOMMERCE")).hits()).isEmpty();
  }

  @Test
  void newDeviceWithHighValueOrAnomalousAmount() {
    assertThat(eval(set.newVector().set("device.is_new", true).set("tx.amount", 2500)).score())
        .isEqualTo(450);
    var anomalous =
        eval(
            set.newVector()
                .set("device.is_new", true)
                .set("tx.amount", 300)
                .set("customer.amount_zscore", 4.25));
    assertThat(anomalous.hits().getFirst().message())
        .isEqualTo("dispositivo novo e valor 300 (4.3 desvios da média)");
    // cliente sem histórico: z-score desconhecido não pune
    assertThat(eval(set.newVector().set("device.is_new", true).set("tx.amount", 300)).hits())
        .isEmpty();
  }

  @Test
  void combinedSignalsAddUpToDeny() {
    var v =
        set.newVector()
            .set(COUNT_10M, 8)
            .set("card.geo_speed_kmh", 1500)
            .set("card.km_from_last", 800)
            .set("card.minutes_since_last", 30)
            .set("tx.channel", "ATM");
    var e = eval(v);
    assertThat(e.score()).isEqualTo(950);
    assertThat(e.outcome()).isEqualTo(Outcome.DENY);
    assertThat(e.hits())
        .extracting(Evaluation.Hit::ruleId)
        .containsExactly("impossible-travel", "velocity-card-10m");
  }
}
