package dev.fraudguard.generator;

import dev.fraudguard.generator.Scenarios.Kind;
import dev.fraudguard.generator.Scenarios.Labeled;
import dev.fraudguard.proto.v1.AlertType;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Reason;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Matriz de confusão e qualidade por regra e por cenário, em Markdown (+ JSONL bruto). */
final class Report {

  /** Contadores de uma matriz de confusão. */
  static final class Cm {
    long tp, fp, fn, tn;

    void add(boolean fraud, boolean flagged) {
      if (fraud && flagged) tp++;
      else if (fraud) fn++;
      else if (flagged) fp++;
      else tn++;
    }

    double precision() {
      return tp + fp == 0 ? Double.NaN : (double) tp / (tp + fp);
    }

    double recall() {
      return tp + fn == 0 ? Double.NaN : (double) tp / (tp + fn);
    }

    double fpr() {
      return fp + tn == 0 ? Double.NaN : (double) fp / (fp + tn);
    }
  }

  static String pct(double v) {
    return Double.isNaN(v) ? "—" : String.format(Locale.ROOT, "%.1f %%", 100 * v);
  }

  static String pct2(double v) {
    return Double.isNaN(v) ? "—" : String.format(Locale.ROOT, "%.2f %%", 100 * v);
  }

  static void write(
      Path md,
      Path raw,
      List<Labeled> txs,
      AtomicReferenceArray<Decision> decisions,
      Map<String, Set<AlertType>> alerts,
      Map<String, Decision> shadow,
      int rate)
      throws IOException {
    var flaggedCm = new Cm();
    var denyCm = new Cm();
    var flaggedHealthy = new Cm(); // só decisões com estado: a qualidade das regras em si
    var shadowHealthy = new Cm(); // o mesmo, para o rule set em shadow (mesmas transações)
    var activeOnShadowed = new Cm(); // o ativo restrito às transações que o shadow também avaliou
    var shadowDeny = new Cm();
    var activeDenyOnShadowed = new Cm();
    Map<String, long[]> shadowByRule = new TreeMap<>();
    long shadowVersion = -1;
    Map<String, long[]> byKind =
        new java.util.LinkedHashMap<>(); // APPROVE, REVIEW, DENY, degradadas
    Map<String, long[]> byRule = new TreeMap<>(); // hits, hits em fraude, fraudes só por ela
    long frauds = 0, degraded = 0, missing = 0;
    // cenário → [qualquer tx sinalizada, alerta do stream]
    Map<Integer, boolean[]> scenario = new HashMap<>();
    Map<Integer, Kind> scenarioKind = new HashMap<>();
    Map<Integer, String> scenarioCard = new HashMap<>();
    Set<String> fraudCards = new HashSet<>();

    Files.createDirectories(raw.getParent());
    try (var jsonl = new PrintWriter(Files.newBufferedWriter(raw))) {
      for (int i = 0; i < txs.size(); i++) {
        Labeled l = txs.get(i);
        Decision d = decisions.get(i);
        String kindKey =
            l.kind() == Kind.CLONED_CARD
                ? (l.fraud() ? "CLONED_CARD (no exterior)" : "CLONED_CARD (compra em casa)")
                : l.kind().name();
        long[] k = byKind.computeIfAbsent(kindKey, x -> new long[5]);
        k[4] = l.fraud() ? 1 : 0;
        if (d == null) {
          missing++;
          continue;
        }
        boolean flagged = d.getOutcome() != Outcome.APPROVE;
        flaggedCm.add(l.fraud(), flagged);
        denyCm.add(l.fraud(), d.getOutcome() == Outcome.DENY);
        k[d.getOutcome().getNumber() - 1]++;
        if (d.getDegraded()) {
          degraded++;
          k[3]++;
        } else {
          flaggedHealthy.add(l.fraud(), flagged);
          Decision sd = shadow.get(l.tx().getTxId());
          if (sd != null) {
            shadowVersion = sd.getRuleSetVersion();
            shadowHealthy.add(l.fraud(), sd.getOutcome() != Outcome.APPROVE);
            activeOnShadowed.add(l.fraud(), flagged);
            shadowDeny.add(l.fraud(), sd.getOutcome() == Outcome.DENY);
            activeDenyOnShadowed.add(l.fraud(), d.getOutcome() == Outcome.DENY);
            for (Reason r : sd.getReasonsList()) {
              long[] c =
                  shadowByRule.computeIfAbsent(
                      r.getRuleId() + " v" + r.getRuleVersion(), x -> new long[2]);
              c[0]++;
              if (l.fraud()) c[1]++;
            }
          }
        }
        if (l.fraud()) frauds++;
        for (Reason r : d.getReasonsList()) {
          long[] c = byRule.computeIfAbsent(r.getRuleId(), x -> new long[3]);
          c[0]++;
          if (l.fraud()) c[1]++;
        }
        if (l.fraud() && flagged && d.getReasonsCount() == 1)
          byRule.get(d.getReasons(0).getRuleId())[2]++;
        if (l.scenario() >= 0) {
          scenarioKind.put(l.scenario(), l.kind());
          scenarioCard.put(l.scenario(), l.tx().getCardId());
          boolean[] s = scenario.computeIfAbsent(l.scenario(), x -> new boolean[2]);
          if (l.fraud() && flagged) s[0] = true;
          if (!l.kind().fraud && flagged) s[0] = true; // falso suspeito sinalizado
          if (l.kind().fraud) fraudCards.add(l.tx().getCardId());
        }
        jsonl.printf(
            Locale.ROOT,
            "{\"tx\":\"%s\",\"kind\":\"%s\",\"fraud\":%b,\"outcome\":\"%s\",\"score\":%d,\"degraded\":%b,\"rules\":%s}%n",
            l.tx().getTxId(),
            l.kind(),
            l.fraud(),
            d.getOutcome(),
            d.getScore(),
            d.getDegraded(),
            d.getReasonsList().stream().map(r -> "\"" + r.getRuleId() + "\"").toList());
      }
    }
    scenario.forEach((id, s) -> s[1] = alerts.containsKey(scenarioCard.get(id)));

    try (var w = new PrintWriter(Files.newBufferedWriter(md))) {
      w.println("# Qualidade das regras (Fase 6)");
      w.println();
      w.printf(
          "> Gerado por `bench/run-quality.sh` em %s. %,d transações de avaliação (%,d fraudes rotuladas, %s), enviadas ao endpoint gRPC a %,d req/s, com o estado de 6 h de histórico (perfis no Redis via stream).%n",
          Instant.now().toString().substring(0, 16) + "Z",
          txs.size(),
          frauds,
          pct2((double) frauds / txs.size()),
          rate);
      w.printf(
          "> Decisões degradadas (sem estado): %,d (%s). Sem resposta: %,d.%n%n",
          degraded, pct2((double) degraded / txs.size()), missing);

      w.println("## Matriz de confusão (por transação)");
      w.println();
      w.println("| critério | VP | FP | FN | VN | precisão | recall | taxa de falso positivo |");
      w.println("|---|---|---|---|---|---|---|---|");
      var rows = new java.util.LinkedHashMap<String, Cm>();
      rows.put("sinalizada (REVIEW ou DENY)", flaggedCm);
      rows.put("negada (DENY)", denyCm);
      // a qualidade das regras em si: sem as decisões que saíram REVIEW por falta de estado
      rows.put("sinalizada, só decisões com estado", flaggedHealthy);
      for (var e : rows.entrySet()) {
        Cm c = e.getValue();
        w.printf(
            "| %s | %,d | %,d | %,d | %,d | %s | %s | %s |%n",
            e.getKey(), c.tp, c.fp, c.fn, c.tn, pct(c.precision()), pct(c.recall()), pct2(c.fpr()));
      }
      w.println();
      w.println("## Por tipo de transação");
      w.println();
      w.println("| tipo | fraude? | transações | APPROVE | REVIEW | DENY | das quais degradadas |");
      w.println("|---|---|---|---|---|---|---|");
      byKind.entrySet().stream()
          .sorted(
              java.util.Comparator.comparing((Map.Entry<String, long[]> e) -> -e.getValue()[4])
                  .thenComparing(Map.Entry::getKey))
          .forEach(
              e -> {
                long[] c = e.getValue();
                long n = c[0] + c[1] + c[2];
                w.printf(
                    "| %s | %s | %,d | %s | %s | %s | %s |%n",
                    e.getKey(),
                    c[4] == 1 ? "sim" : "não",
                    n,
                    pct((double) c[0] / n),
                    pct((double) c[1] / n),
                    pct((double) c[2] / n),
                    pct((double) c[3] / n));
              });
      w.println();
      w.println("## Por regra");
      w.println();
      w.println(
          "| regra | disparos | em fraude | precisão da regra | recall (fraudes que ela pegou) | fraudes que só ela pegou |");
      w.println("|---|---|---|---|---|---|");
      long totalFrauds = frauds;
      byRule.forEach(
          (rule, c) ->
              w.printf(
                  "| `%s` | %,d | %,d | %s | %s | %,d |%n",
                  rule,
                  c[0],
                  c[1],
                  pct((double) c[1] / c[0]),
                  pct((double) c[1] / totalFrauds),
                  c[2]));
      w.println();
      w.println("## Síncrono vs. assíncrono (por cenário / cartão)");
      w.println();
      w.println(
          "| cenário | fraude? | cenários | sinalizado no síncrono | alerta do stream | só o stream | nenhum |");
      w.println("|---|---|---|---|---|---|---|");
      Map<Kind, long[]> sc = new EnumMap<>(Kind.class);
      scenario.forEach(
          (id, s) -> {
            long[] c = sc.computeIfAbsent(scenarioKind.get(id), x -> new long[5]);
            c[0]++;
            if (s[0]) c[1]++;
            if (s[1]) c[2]++;
            if (s[1] && !s[0]) c[3]++;
            if (!s[0] && !s[1]) c[4]++;
          });
      sc.forEach(
          (kind, c) ->
              w.printf(
                  "| %s | %s | %,d | %s | %s | %s | %s |%n",
                  kind,
                  kind.fraud ? "sim" : "não",
                  c[0],
                  pct((double) c[1] / c[0]),
                  pct((double) c[2] / c[0]),
                  pct((double) c[3] / c[0]),
                  pct((double) c[4] / c[0])));
      long falseAlerts =
          alerts.keySet().stream().filter(card -> !fraudCards.contains(card)).count();
      w.println();
      w.printf(
          "Cartões com alerta do stream sem cenário de fraude: %,d (de %,d cartões com alerta).%n",
          falseAlerts, alerts.size());
      if (shadowHealthy.tp + shadowHealthy.fp + shadowHealthy.fn + shadowHealthy.tn > 0) {
        w.println();
        w.printf(
            "## Shadow: rule set v%d contra o ativo (mesmas transações, só decisões com estado)%n%n",
            shadowVersion);
        w.println(
            "| rule set | critério | VP | FP | FN | precisão | recall | taxa de falso positivo |");
        w.println("|---|---|---|---|---|---|---|---|");
        var srows = new java.util.LinkedHashMap<String, Cm>();
        srows.put("ativo | sinalizada", activeOnShadowed);
        srows.put("shadow | sinalizada", shadowHealthy);
        srows.put("ativo | negada", activeDenyOnShadowed);
        srows.put("shadow | negada", shadowDeny);
        srows.forEach(
            (k, c) ->
                w.printf(
                    "| %s | %,d | %,d | %,d | %s | %s | %s |%n",
                    k, c.tp, c.fp, c.fn, pct(c.precision()), pct(c.recall()), pct2(c.fpr())));
        w.println();
        w.println("| regra (shadow) | disparos | em fraude | precisão |");
        w.println("|---|---|---|---|");
        shadowByRule.forEach(
            (rule, c) ->
                w.printf(
                    "| `%s` | %,d | %,d | %s |%n", rule, c[0], c[1], pct((double) c[1] / c[0])));
      }
    }
  }

  private Report() {}
}
