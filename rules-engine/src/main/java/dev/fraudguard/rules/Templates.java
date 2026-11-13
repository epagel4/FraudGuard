package dev.fraudguard.rules;

import dev.fraudguard.rules.Condition.Operand.FeatureRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mensagens de motivo com {@code {feature}} ou {@code {feature[PT10M]}}. Uma feature com janela
 * pode ser citada sem a janela se a condição da regra usa exatamente uma janela dela.
 */
final class Templates {

  sealed interface Part {}

  record Text(String value) implements Part {}

  record Ref(FeatureKey key, FeatureType type) implements Part {}

  private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-z_.]+)(?:\\[([A-Z0-9]+)])?}");

  private Templates() {}

  /**
   * @throws IllegalArgumentException com a explicação, para virar Problem no parser
   */
  static List<Part> parse(String template, Condition when) {
    var parts = new ArrayList<Part>();
    if (template == null) {
      return parts;
    }
    Set<FeatureKey> used = featuresOf(when);
    Matcher m = PLACEHOLDER.matcher(template);
    int last = 0;
    while (m.find()) {
      if (m.start() > last) {
        parts.add(new Text(template.substring(last, m.start())));
      }
      var feature =
          FeatureCatalog.find(m.group(1))
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "feature desconhecida no motivo: {" + m.group(1) + "}"));
      Duration window = null;
      if (feature.windowed()) {
        if (m.group(2) != null) {
          window = Duration.parse(m.group(2));
        } else {
          var windows = used.stream().filter(k -> k.name().equals(feature.name())).toList();
          if (windows.size() != 1) {
            throw new IllegalArgumentException(
                "{"
                    + feature.name()
                    + "} é ambíguo: a condição usa "
                    + windows.size()
                    + " janelas; use {"
                    + feature.name()
                    + "[PT10M]}");
          }
          window = windows.getFirst().window();
        }
      }
      parts.add(new Ref(FeatureKey.of(feature.name(), window), feature.type()));
      last = m.end();
    }
    if (last < template.length()) {
      parts.add(new Text(template.substring(last)));
    }
    return parts;
  }

  static Set<FeatureKey> featuresOf(Condition c) {
    var out = new LinkedHashSet<FeatureKey>();
    collect(c, out);
    return out;
  }

  private static void collect(Condition c, Set<FeatureKey> out) {
    switch (c) {
      case Condition.All a -> a.items().forEach(i -> collect(i, out));
      case Condition.Any a -> a.items().forEach(i -> collect(i, out));
      case Condition.Not n -> collect(n.item(), out);
      case Condition.Compare cmp -> {
        out.add(cmp.left().key());
        cmp.right()
            .forEach(
                r -> {
                  if (r instanceof FeatureRef f) {
                    out.add(f.key());
                  }
                });
      }
    }
  }
}
