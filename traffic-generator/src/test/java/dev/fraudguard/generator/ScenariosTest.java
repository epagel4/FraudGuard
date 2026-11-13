package dev.fraudguard.generator;

import static org.assertj.core.api.Assertions.assertThat;

import dev.fraudguard.generator.Scenarios.Kind;
import dev.fraudguard.generator.Scenarios.Labeled;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ScenariosTest {

  static final long FROM = 1_794_000_000_000L, TO = FROM + 2 * 3_600_000L;
  final List<Labeled> txs =
      new Scenarios(new Synthetic(40_000, 7), FROM, TO).build(Scenarios.Mix.standard());

  @Test
  void eachScenarioOwnsItsCard() {
    Map<String, Set<Integer>> scenariosByCard = new HashMap<>();
    txs.stream()
        .filter(l -> l.scenario() >= 0)
        .forEach(
            l ->
                scenariosByCard
                    .computeIfAbsent(l.tx().getCardId(), k -> new HashSet<>())
                    .add(l.scenario()));
    assertThat(scenariosByCard.values()).allSatisfy(s -> assertThat(s).hasSize(1));
  }

  @Test
  void labelsAndVolumesMatchTheMix() {
    var m = Scenarios.Mix.standard();
    long frauds = txs.stream().filter(Labeled::fraud).count();
    assertThat((double) frauds / txs.size()).isBetween(0.01, 0.02);
    assertThat(txs).allSatisfy(l -> assertThat(l.tx().getEventTimeMs()).isBetween(FROM, TO));
    assertThat(txs)
        .isSortedAccordingTo(java.util.Comparator.comparingLong(l -> l.tx().getEventTimeMs()));
    // cartão clonado: uma compra legítima em casa + uma fraude no exterior
    var cloned =
        txs.stream()
            .filter(l -> l.kind() == Kind.CLONED_CARD)
            .collect(Collectors.partitioningBy(Labeled::fraud));
    assertThat(cloned.get(true))
        .hasSize(m.cloned())
        .allSatisfy(l -> assertThat(l.tx().getCountry()).isNotEqualTo("BR"));
    assertThat(cloned.get(false)).hasSize(m.cloned());
    // falsos suspeitos nunca são fraude
    assertThat(txs).filteredOn(l -> l.kind().name().startsWith("LEGIT")).noneMatch(Labeled::fraud);
    assertThat(txs.stream().map(l -> l.tx().getTxId()).distinct().count()).isEqualTo(txs.size());
  }

  @Test
  void domesticFlightsArePhysicallyPossible() {
    Map<Integer, List<Labeled>> flights =
        txs.stream()
            .filter(l -> l.kind() == Kind.LEGIT_DOMESTIC_FLIGHT)
            .collect(Collectors.groupingBy(Labeled::scenario));
    assertThat(flights).isNotEmpty();
    flights
        .values()
        .forEach(
            f -> {
              var a = f.get(0).tx();
              var b = f.get(1).tx();
              double km =
                  Scenarios.haversine(
                      new double[] {a.getLat(), a.getLon()}, new double[] {b.getLat(), b.getLon()});
              double hours = (b.getEventTimeMs() - a.getEventTimeMs()) / 3.6e6;
              assertThat(km / hours).isLessThan(900); // abaixo da regra de viagem impossível
            });
  }
}
