package dev.fraudguard.rules;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fraudguard.rules.Condition.Op;
import dev.fraudguard.rules.Condition.Operand;
import dev.fraudguard.rules.Condition.Operand.FeatureRef;
import dev.fraudguard.rules.Condition.Operand.Literal;
import dev.fraudguard.rules.RuleSetDefinition.Rule;
import dev.fraudguard.rules.RuleSetDefinition.Thresholds;
import dev.fraudguard.rules.RuleValidationException.Problem;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JSON → AST validada. Coleta TODOS os problemas (não para no primeiro), cada um com o caminho
 * JSON, para a API de regras devolver um 400 útil. Limites existem para o custo de avaliação ser
 * previsível.
 */
public final class RuleParser {

  public static final int MAX_DEPTH = 8;
  public static final int MAX_NODES = 64;
  public static final int MAX_RULES = 500;
  public static final int MAX_LIST = 256;
  public static final int MAX_POINTS = 1000;
  static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{1,62}");
  static final Set<String> KNOWN_REQUIRES = Set.of("redis");
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Map<String, Op> OPS =
      Map.of(
          "gt",
          Op.GT,
          "gte",
          Op.GTE,
          "lt",
          Op.LT,
          "lte",
          Op.LTE,
          "eq",
          Op.EQ,
          "in",
          Op.IN,
          "between",
          Op.BETWEEN);

  private final List<Problem> problems = new ArrayList<>();
  private int nodes;

  private RuleParser() {}

  public static RuleSetDefinition parseRuleSet(String json) {
    var p = new RuleParser();
    var def = p.ruleSet(p.read(json));
    p.throwIfInvalid();
    return def;
  }

  public static Rule parseRule(String json) {
    var p = new RuleParser();
    var rule = p.rule(p.read(json), "$");
    p.throwIfInvalid();
    return rule;
  }

  private JsonNode read(String json) {
    try {
      return JSON.readTree(json);
    } catch (JsonProcessingException e) {
      problems.add(new Problem("$", "JSON inválido: " + e.getOriginalMessage()));
      throw new RuleValidationException(problems);
    }
  }

  private void throwIfInvalid() {
    if (!problems.isEmpty()) {
      throw new RuleValidationException(problems);
    }
  }

  private void problem(String path, String message) {
    problems.add(new Problem(path, message));
  }

  private RuleSetDefinition ruleSet(JsonNode n) {
    if (n == null || !n.isObject()) {
      problem("$", "esperado um objeto com thresholds e rules");
      return null;
    }
    long version = n.path("version").asLong(0);
    if (version < 0) {
      problem("$.version", "deve ser ≥ 0");
    }
    Thresholds thresholds = thresholds(n.get("thresholds"), "$.thresholds");
    var rules = new ArrayList<Rule>();
    JsonNode arr = n.get("rules");
    if (arr == null || !arr.isArray()) {
      problem("$.rules", "obrigatório (lista de regras)");
    } else if (arr.size() > MAX_RULES) {
      problem("$.rules", "no máximo " + MAX_RULES + " regras");
    } else {
      var ids = new HashSet<String>();
      for (int i = 0; i < arr.size(); i++) {
        Rule r = rule(arr.get(i), "$.rules[" + i + "]");
        if (r != null && !ids.add(r.id())) {
          problem("$.rules[" + i + "].id", "id repetido no rule set: " + r.id());
        }
        rules.add(r);
      }
    }
    return new RuleSetDefinition(version, thresholds, rules);
  }

  private Thresholds thresholds(JsonNode n, String path) {
    if (n == null || !n.isObject()) {
      problem(path, "obrigatório: {\"review\": N, \"deny\": M}");
      return null;
    }
    int review = n.path("review").asInt(-1);
    int deny = n.path("deny").asInt(-1);
    if (!(0 < review && review < deny && deny <= MAX_POINTS)) {
      problem(path, "exige 0 < review < deny ≤ " + MAX_POINTS);
    }
    return new Thresholds(review, deny);
  }

  private Rule rule(JsonNode n, String path) {
    if (n == null || !n.isObject()) {
      problem(path, "regra deve ser um objeto");
      return null;
    }
    nodes = 0;
    String id = n.path("id").asText(null);
    if (id == null || !ID.matcher(id).matches()) {
      problem(path + ".id", "obrigatório: minúsculas, dígitos e hífen (2-63 caracteres)");
    }
    int version = n.path("version").asInt(0);
    String description = n.path("description").asText("");
    if (description.length() > 500) {
      problem(path + ".description", "no máximo 500 caracteres");
    }
    Condition when = condition(n.get("when"), path + ".when", 1);
    JsonNode then = n.get("then");
    int points = 0;
    Outcome floor = null;
    String reason = null;
    if (then == null || !then.isObject()) {
      problem(path + ".then", "obrigatório: {\"points\": N}");
    } else {
      if (!then.path("points").isInt()
          || then.get("points").asInt() < 0
          || then.get("points").asInt() > MAX_POINTS) {
        problem(path + ".then.points", "inteiro entre 0 e " + MAX_POINTS);
      } else {
        points = then.get("points").asInt();
      }
      if (then.has("outcome")) {
        try {
          floor = Outcome.valueOf(then.get("outcome").asText().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
          problem(path + ".then.outcome", "APPROVE, REVIEW ou DENY");
        }
      }
      reason = then.path("reason").asText(null);
      if (reason != null && reason.length() > 300) {
        problem(path + ".then.reason", "no máximo 300 caracteres");
      } else if (reason != null && when != null) {
        try {
          Templates.parse(reason, when);
        } catch (IllegalArgumentException | DateTimeParseException e) {
          problem(path + ".then.reason", e.getMessage());
        }
      }
    }
    var requires = new LinkedHashSet<String>();
    JsonNode req = n.get("requires");
    if (req != null) {
      if (!req.isArray()) {
        problem(path + ".requires", "lista");
      } else {
        for (int i = 0; i < req.size(); i++) {
          String r = req.get(i).asText();
          if (!KNOWN_REQUIRES.contains(r)) {
            problem(
                path + ".requires[" + i + "]",
                "dependência desconhecida: " + r + " (conhecidas: " + KNOWN_REQUIRES + ")");
          }
          requires.add(r);
        }
      }
    }
    return new Rule(id, version, description, when, points, floor, reason, Set.copyOf(requires));
  }

  private Condition condition(JsonNode n, String path, int depth) {
    if (++nodes == MAX_NODES + 1) {
      problem(path, "condição grande demais: no máximo " + MAX_NODES + " nós por regra");
    }
    if (depth > MAX_DEPTH) {
      problem(path, "profundidade acima de " + MAX_DEPTH);
      return null;
    }
    if (n == null || !n.isObject() || n.size() != 1) {
      problem(path, "condição deve ser um objeto com exatamente um operador");
      return null;
    }
    Iterator<String> names = n.fieldNames();
    String op = names.next();
    JsonNode arg = n.get(op);
    String here = path + "." + op;
    switch (op) {
      case "all", "any" -> {
        if (!arg.isArray() || arg.isEmpty()) {
          problem(here, "lista não vazia de condições");
          return null;
        }
        var items = new ArrayList<Condition>();
        for (int i = 0; i < arg.size(); i++) {
          items.add(condition(arg.get(i), here + "[" + i + "]", depth + 1));
        }
        if (items.contains(null)) {
          return null;
        }
        return op.equals("all")
            ? new Condition.All(List.copyOf(items))
            : new Condition.Any(List.copyOf(items));
      }
      case "not" -> {
        Condition inner = condition(arg, here, depth + 1);
        return inner == null ? null : new Condition.Not(inner);
      }
      default -> {
        Op cmp = OPS.get(op);
        if (cmp == null) {
          problem(
              here, "operador desconhecido (use all, any, not, gt, gte, lt, lte, eq, in, between)");
          return null;
        }
        return compare(cmp, arg, here);
      }
    }
  }

  private Condition compare(Op op, JsonNode arg, String path) {
    int arity = op == Op.BETWEEN ? 3 : 2;
    if (!arg.isArray() || arg.size() != arity) {
      problem(path, op.name().toLowerCase(Locale.ROOT) + " recebe " + arity + " operandos");
      return null;
    }
    Operand first = operand(arg.get(0), path + "[0]");
    if (first == null) {
      return null;
    }
    if (!(first instanceof FeatureRef left)) {
      problem(path + "[0]", "o primeiro operando deve ser uma feature ({\"f\": ...})");
      return null;
    }
    var rights = new ArrayList<Operand>();
    for (int i = 1; i < arity; i++) {
      rights.add(operand(arg.get(i), path + "[" + i + "]"));
    }
    if (rights.contains(null)) {
      return null;
    }
    boolean ok =
        switch (op) {
          case GT, GTE, LT, LTE -> left.type() == FeatureType.NUMBER && isNumber(rights.getFirst());
          case EQ -> sameType(left.type(), rights.getFirst());
          case IN -> isList(left.type(), rights.getFirst());
          case BETWEEN ->
              left.type() == FeatureType.NUMBER
                  && rights.stream()
                      .allMatch(r -> r instanceof Literal l && l.value() instanceof Double);
        };
    if (!ok) {
      problem(
          path,
          "tipos incompatíveis: "
              + op.name().toLowerCase(Locale.ROOT)
              + " sobre "
              + left.key()
              + " ("
              + left.type()
              + ")");
      return null;
    }
    if (op == Op.BETWEEN
        && (Double) ((Literal) rights.get(0)).value()
            > (Double) ((Literal) rights.get(1)).value()) {
      problem(path, "between exige mínimo ≤ máximo");
      return null;
    }
    return new Condition.Compare(op, left, List.copyOf(rights));
  }

  private static boolean isNumber(Operand o) {
    return o instanceof Literal l
        ? l.value() instanceof Double
        : ((FeatureRef) o).type() == FeatureType.NUMBER;
  }

  private static boolean sameType(FeatureType type, Operand o) {
    if (o instanceof FeatureRef f) {
      return f.type() == type;
    }
    Object v = ((Literal) o).value();
    return switch (type) {
      case NUMBER -> v instanceof Double;
      case BOOLEAN -> v instanceof Boolean;
      case STRING -> v instanceof String;
    };
  }

  private static boolean isList(FeatureType type, Operand o) {
    if (!(o instanceof Literal l) || !(l.value() instanceof List<?> list) || list.isEmpty()) {
      return false;
    }
    Class<?> element =
        type == FeatureType.NUMBER
            ? Double.class
            : type == FeatureType.STRING ? String.class : null;
    return element != null && list.stream().allMatch(element::isInstance);
  }

  private Operand operand(JsonNode n, String path) {
    if (n == null || !n.isObject() || !(n.has("f") ^ n.has("v"))) {
      problem(path, "operando deve ser {\"f\": feature} ou {\"v\": valor}");
      return null;
    }
    if (n.has("v")) {
      return literal(n.get("v"), path + ".v");
    }
    String name = n.get("f").asText();
    var feature = FeatureCatalog.find(name).orElse(null);
    if (feature == null) {
      problem(path + ".f", "feature desconhecida: " + name);
      return null;
    }
    Duration window = null;
    if (feature.windowed()) {
      if (!n.has("window")) {
        problem(path, name + " exige \"window\" (ISO-8601, ex.: PT10M)");
        return null;
      }
      try {
        window = Duration.parse(n.get("window").asText());
      } catch (DateTimeParseException e) {
        problem(path + ".window", "duração ISO-8601 inválida (ex.: PT10M)");
        return null;
      }
      if (window.compareTo(FeatureCatalog.MIN_WINDOW) < 0
          || window.compareTo(FeatureCatalog.MAX_WINDOW) > 0) {
        problem(
            path + ".window",
            "janela entre " + FeatureCatalog.MIN_WINDOW + " e " + FeatureCatalog.MAX_WINDOW);
        return null;
      }
    } else if (n.has("window")) {
      problem(path + ".window", name + " não tem janela");
      return null;
    }
    return new FeatureRef(FeatureKey.of(name, window), feature.type());
  }

  private Operand literal(JsonNode v, String path) {
    if (v.isNumber()) {
      return new Literal(v.doubleValue());
    }
    if (v.isBoolean()) {
      return new Literal(v.booleanValue());
    }
    if (v.isTextual()) {
      return new Literal(v.textValue());
    }
    if (v.isArray() && !v.isEmpty() && v.size() <= MAX_LIST) {
      var items = new ArrayList<Object>();
      boolean numbers = v.get(0).isNumber();
      for (JsonNode item : v) {
        if (numbers ? !item.isNumber() : !item.isTextual()) {
          problem(path, "lista deve ser só de números ou só de textos");
          return null;
        }
        items.add(numbers ? item.doubleValue() : item.textValue());
      }
      return new Literal(List.copyOf(items));
    }
    problem(path, "valor deve ser número, booleano, texto ou lista (1 a " + MAX_LIST + " itens)");
    return null;
  }
}
