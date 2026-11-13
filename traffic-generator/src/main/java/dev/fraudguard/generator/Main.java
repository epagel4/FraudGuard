package dev.fraudguard.generator;

import java.util.HashMap;
import java.util.Map;

/**
 * Uso:
 *
 * <pre>
 *   flood --events 3000000 [--cards 100000] [--bootstrap localhost:9092]
 *   lag   --group fraudguard-stream [--bootstrap localhost:9092]
 *   quality [--grpc localhost:9090] [--cards 40000] [--rate 1500] [--report docs/rule-quality-report.md]
 * </pre>
 */
public final class Main {
  public static void main(String[] args) throws Exception {
    if (args.length == 0) {
      System.err.println("uso: flood|lag [--opção valor]...");
      System.exit(2);
    }
    Map<String, String> o = new HashMap<>();
    for (int i = 1; i + 1 < args.length; i += 2)
      o.put(args[i].replaceFirst("^--", ""), args[i + 1]);
    String bootstrap = o.getOrDefault("bootstrap", "localhost:9092");
    switch (args[0]) {
      case "flood" ->
          Flood.run(
              bootstrap,
              Long.parseLong(o.getOrDefault("events", "1000000")),
              Integer.parseInt(o.getOrDefault("cards", "100000")));
      case "lag" -> LagMeter.run(bootstrap, o.getOrDefault("group", "fraudguard-stream"));
      case "quality" ->
          Quality.run(
              bootstrap,
              o.getOrDefault("grpc", "localhost:9090"),
              o.getOrDefault("stream-group", "fraudguard-stream"),
              Integer.parseInt(o.getOrDefault("cards", "40000")),
              Integer.parseInt(o.getOrDefault("rate", "1500")),
              java.nio.file.Path.of(o.getOrDefault("report", "docs/rule-quality-report.md")),
              java.nio.file.Path.of(o.getOrDefault("raw", "bench/results/phase6-quality.jsonl")));
      default -> {
        System.err.println("comando desconhecido: " + args[0]);
        System.exit(2);
      }
    }
  }

  private Main() {}
}
