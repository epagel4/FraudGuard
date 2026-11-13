package dev.fraudguard.decision;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.fraudguard.rules.RuleCompiler;
import dev.fraudguard.rules.RuleParser;
import dev.fraudguard.rules.RuleValidationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Regras em runtime (design.md §5): criar versões, montar snapshots, ativar, pôr em shadow e fazer
 * rollback, sem deploy. A ativação vale para todas as instâncias via {@link RuleSetChannel}.
 */
@RestController
@RequestMapping("/v1")
public class RuleAdminController {

  private final RuleStore store;
  private final RuleSetChannel channel;
  private final DecisionEngine engine;
  private final ObjectMapper json;

  public RuleAdminController(
      RuleStore store, RuleSetChannel channel, DecisionEngine engine, ObjectMapper json) {
    this.store = store;
    this.channel = channel;
    this.engine = engine;
    this.json = json;
  }

  /** Nova versão de uma regra. O corpo é o JSON de docs/rules-format.md, sem "version". */
  @PostMapping("/rules")
  ResponseEntity<Map<String, Object>> createRule(
      @RequestBody String body, @RequestHeader("X-Actor") String actor) throws Exception {
    var rule = RuleParser.parseRule(body); // valida: 400 com o caminho de cada erro
    ObjectNode node = (ObjectNode) json.readTree(body);
    node.remove("version"); // a versão é do servidor
    int version = store.createRule(rule.id(), node, actor);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(Map.of("id", rule.id(), "version", version));
  }

  @GetMapping("/rules/{id}")
  ResponseEntity<Map<String, Object>> rule(@PathVariable String id) {
    return store
        .rule(id, null)
        .map(
            latest ->
                ResponseEntity.ok(
                    Map.<String, Object>of(
                        "id", id, "latest", latest, "versions", store.ruleVersions(id))))
        .orElse(ResponseEntity.notFound().build());
  }

  /**
   * Snapshot imutável: {@code {"thresholds": {...}, "rules": [{"id": "...", "version": 2}, ...]}}.
   * Sem "version" numa regra, vale a mais recente no momento da criação (e fica fixada).
   */
  @PostMapping("/rule-sets")
  ResponseEntity<Map<String, Object>> createRuleSet(
      @RequestBody JsonNode body, @RequestHeader("X-Actor") String actor) {
    var refs = json.createArrayNode();
    var rules = json.createArrayNode();
    for (JsonNode ref : body.path("rules")) {
      String id = ref.path("id").asText();
      Integer v = ref.hasNonNull("version") ? ref.get("version").asInt() : null;
      JsonNode def =
          store
              .rule(id, v)
              .orElseThrow(
                  () -> new NotFound("regra " + id + (v == null ? "" : " v" + v) + " não existe"));
      rules.add(def);
      refs.addObject().put("id", id).put("version", def.path("version").asInt());
    }
    long version = store.nextRuleSetVersion();
    ObjectNode snapshot = json.createObjectNode().put("version", version);
    snapshot.set("thresholds", body.path("thresholds"));
    snapshot.set("rules", rules);
    RuleCompiler.compile(snapshot.toString()); // valida o conjunto: limiares, ids repetidos...
    store.createRuleSet(version, snapshot.toString(), refs.toString(), actor);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(Map.of("version", version, "rules", refs));
  }

  @GetMapping("/rule-sets/{version}")
  ResponseEntity<Map<String, Object>> ruleSet(@PathVariable long version) throws Exception {
    var row =
        store
            .ruleSet(version)
            .orElseThrow(() -> new NotFound("rule set v" + version + " não existe"));
    return ResponseEntity.ok(
        Map.of(
            "version",
            row.version(),
            "status",
            row.status(),
            "snapshot",
            json.readTree(row.snapshot())));
  }

  @PostMapping("/rule-sets/{version}/activate")
  Map<String, Object> activate(@PathVariable long version, @RequestHeader("X-Actor") String actor) {
    return activate(version, "ACTIVATE", actor);
  }

  @PostMapping("/rule-sets/rollback")
  Map<String, Object> rollback(@RequestHeader("X-Actor") String actor) {
    long previous =
        store.previousActive().orElseThrow(() -> new Conflict("não há versão ativa anterior"));
    return activate(previous, "ROLLBACK", actor);
  }

  private Map<String, Object> activate(long version, String action, String actor) {
    var row =
        store
            .ruleSet(version)
            .orElseThrow(() -> new NotFound("rule set v" + version + " não existe"));
    boolean wasShadow = "SHADOW".equals(row.status());
    store.activate(
        version,
        "ACTIVE",
        action,
        actor,
        () -> {
          channel.publish(RuleSetChannel.ACTIVE, row.snapshot());
          // promovida do shadow: o shadow deixa de existir (senão avaliaria o mesmo que o ativo)
          if (wasShadow) channel.publish(RuleSetChannel.SHADOW, null);
        });
    return Map.of("active", version, "action", action);
  }

  @PostMapping("/rule-sets/{version}/shadow")
  Map<String, Object> shadow(@PathVariable long version, @RequestHeader("X-Actor") String actor) {
    var row =
        store
            .ruleSet(version)
            .orElseThrow(() -> new NotFound("rule set v" + version + " não existe"));
    if ("ACTIVE".equals(row.status())) throw new Conflict("v" + version + " já está ativo");
    store.activate(
        version,
        "SHADOW",
        "SHADOW",
        actor,
        () -> channel.publish(RuleSetChannel.SHADOW, row.snapshot()));
    return Map.of("shadow", version);
  }

  @DeleteMapping("/rule-sets/shadow")
  Map<String, Object> shadowOff(@RequestHeader("X-Actor") String actor) {
    store.shadowOff(actor, () -> channel.publish(RuleSetChannel.SHADOW, null));
    return Map.of("shadow", "desligado");
  }

  /** O que ESTA instância está avaliando agora (para conferir o hot reload). */
  @GetMapping("/rule-sets/current")
  Map<String, Object> current() {
    var r = engine.rules();
    var m = new LinkedHashMap<String, Object>();
    m.put("active", r.active().version());
    m.put("shadow", r.shadow() == null ? null : r.shadow().version());
    return m;
  }

  @GetMapping("/rule-sets/activations")
  Object activations() {
    return store.activations();
  }

  // ---- erros ------------------------------------------------------------------------------------

  static final class NotFound extends RuntimeException {
    NotFound(String m) {
      super(m);
    }
  }

  static final class Conflict extends RuntimeException {
    Conflict(String m) {
      super(m);
    }
  }

  @ExceptionHandler(RuleValidationException.class)
  ProblemDetail invalid(RuleValidationException e) {
    var pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "regra inválida");
    pd.setProperty(
        "problems",
        e.problems().stream().map(p -> Map.of("path", p.path(), "message", p.message())).toList());
    return pd;
  }

  @ExceptionHandler(NotFound.class)
  ProblemDetail notFound(NotFound e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
  }

  @ExceptionHandler(Conflict.class)
  ProblemDetail conflict(Conflict e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
  }

  /** Banco ou Kafka fora: a API de regras para; as decisões seguem com o rule set em memória. */
  @ExceptionHandler({
    RuleStore.StoreUnavailableException.class,
    DataAccessException.class,
    IllegalStateException.class
  })
  ProblemDetail unavailable(RuntimeException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
  }
}
