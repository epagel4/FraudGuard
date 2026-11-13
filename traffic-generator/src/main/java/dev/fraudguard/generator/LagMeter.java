package dev.fraudguard.generator;

import java.util.Map;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;

/**
 * Throughput do stream medido de fora, pelos offsets que o grupo confirma (com EOS, offset
 * confirmado = evento processado e saída gravada na mesma transação). Termina quando o atraso em
 * transactions e no tópico de repartição chega a zero.
 */
final class LagMeter {

  static void run(String bootstrap, String group) throws Exception {
    try (Admin admin = Admin.create(Map.of("bootstrap.servers", bootstrap))) {
      long startNs = 0, lastSource = -1, startSource = -1;
      long peak = 0;
      System.out.println("  t(s)  confirmados  eventos/s  atraso");
      long t0 = System.nanoTime();
      while (true) {
        var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
        var tps = committed.keySet();
        Map<TopicPartition, Long> ends =
            tps.isEmpty()
                ? Map.of()
                : admin
                    .listOffsets(
                        tps.stream().collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.latest())))
                    .all()
                    .get()
                    .entrySet()
                    .stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().offset()));
        long source = 0, lag = 0;
        for (var e : committed.entrySet()) {
          if (e.getValue() == null) continue;
          long l = ends.getOrDefault(e.getKey(), 0L) - e.getValue().offset();
          lag += Math.max(0, l);
          if (e.getKey().topic().equals("transactions")) source += e.getValue().offset();
        }
        long now = System.nanoTime();
        // contagem e tempo partem da mesma amostra: o primeiro commit visível do grupo
        if (startSource < 0 && source > 0) {
          startSource = source;
          startNs = now;
        }
        long rate = lastSource < 0 ? 0 : source - lastSource;
        peak = Math.max(peak, rate);
        System.out.printf("  %4.0f  %,11d  %,9d  %,d%n", (now - t0) / 1e9, source, rate, lag);
        if (startSource >= 0 && source > startSource && lag == 0) {
          double s = (now - startNs) / 1e9;
          long processed = source - startSource;
          System.out.printf(
              "stream: %,d eventos em %.1f s = %,.0f eventos/s em média (pico de 1 s: %,d)%n",
              processed, s, processed / s, peak);
          return;
        }
        lastSource = source;
        Thread.sleep(1000);
      }
    }
  }

  private LagMeter() {}
}
