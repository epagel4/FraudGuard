package dev.fraudguard.decision;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Regras e rule sets versionados (V1__rules.sql). Nada é editado no lugar. */
@Component
public class RuleStore {

  record RuleSetRow(long version, String snapshot, String status) {}

  record Activation(long version, String action, String actor, String at) {}

  private final JdbcClient db;
  private final TransactionTemplate tx;
  private final RuleSchema schema;
  private final ObjectMapper json;

  public RuleStore(JdbcClient db, TransactionTemplate tx, RuleSchema schema, ObjectMapper json) {
    this.db = db;
    this.tx = tx;
    this.schema = schema;
    this.json = json;
  }

  private void requireReady() {
    if (!schema.ready()) throw new StoreUnavailableException();
  }

  /** Nova versão de uma regra (1, 2, ...). O JSON já foi validado pelo RuleParser. */
  int createRule(String id, ObjectNode definition, String actor) {
    requireReady();
    return tx.execute(
        s -> {
          // serializa criações concorrentes da mesma regra
          db.sql("SELECT pg_advisory_xact_lock(hashtext(:id))").param("id", id).query().singleRow();
          int version =
              db.sql("SELECT coalesce(max(version), 0) + 1 FROM rules WHERE id = :id")
                  .param("id", id)
                  .query(Integer.class)
                  .single();
          definition.put("version", version);
          db.sql(
                  "INSERT INTO rules (id, version, definition, created_by) VALUES (:id, :v, :d::jsonb, :a)")
              .param("id", id)
              .param("v", version)
              .param("d", definition.toString())
              .param("a", actor)
              .update();
          return version;
        });
  }

  Optional<JsonNode> rule(String id, Integer version) {
    requireReady();
    String sql =
        version == null
            ? "SELECT definition::text FROM rules WHERE id = :id ORDER BY version DESC LIMIT 1"
            : "SELECT definition::text FROM rules WHERE id = :id AND version = :v";
    var q = db.sql(sql).param("id", id);
    if (version != null) q = q.param("v", version);
    return q.query(String.class).optional().map(this::parse);
  }

  List<Map<String, Object>> ruleVersions(String id) {
    requireReady();
    return db.sql(
            "SELECT version, created_by, created_at::text FROM rules WHERE id = :id ORDER BY version")
        .param("id", id)
        .query()
        .listOfRows();
  }

  /** Reserva a versão antes, porque o snapshot carrega o próprio número. */
  long nextRuleSetVersion() {
    requireReady();
    return db.sql("SELECT nextval('rule_sets_version_seq')").query(Long.class).single();
  }

  void createRuleSet(long version, String snapshot, String refs, String actor) {
    requireReady();
    db.sql(
            "INSERT INTO rule_sets (version, snapshot, rule_refs, created_by) VALUES (:v, :s::jsonb, :r::jsonb, :a)")
        .param("v", version)
        .param("s", snapshot)
        .param("r", refs)
        .param("a", actor)
        .update();
  }

  Optional<RuleSetRow> ruleSet(long version) {
    requireReady();
    return db.sql("SELECT version, snapshot::text, status FROM rule_sets WHERE version = :v")
        .param("v", version)
        .query(RuleSetRow.class)
        .optional();
  }

  /**
   * Ativa (ACTIVE) ou põe em shadow uma versão, registra na trilha e só confirma a transação depois
   * que {@code publish} confirmar no Kafka: o banco nunca diz "ativo" para algo que as instâncias
   * não receberam.
   *
   * <p>shortcut: se o commit falhar depois da publicação, o tópico fica à frente do banco (as
   * instâncias servem a versão nova; a trilha não registra). Um outbox resolveria; volume de
   * ativações não justifica agora.
   */
  void activate(long version, String role, String action, String actor, Runnable publish) {
    requireReady();
    tx.executeWithoutResult(
        s -> {
          db.sql("LOCK TABLE rule_sets IN SHARE ROW EXCLUSIVE MODE").update();
          db.sql("UPDATE rule_sets SET status = 'RETIRED' WHERE status = :role")
              .param("role", role)
              .update();
          db.sql("UPDATE rule_sets SET status = :role WHERE version = :v")
              .param("role", role)
              .param("v", version)
              .update();
          db.sql("INSERT INTO rule_set_activations (version, action, actor) VALUES (:v, :act, :a)")
              .param("v", version)
              .param("act", action)
              .param("a", actor)
              .update();
          publish.run();
        });
  }

  void shadowOff(String actor, Runnable publish) {
    requireReady();
    tx.executeWithoutResult(
        s -> {
          db.sql("UPDATE rule_sets SET status = 'RETIRED' WHERE status = 'SHADOW'").update();
          db.sql(
                  "INSERT INTO rule_set_activations (version, action, actor) VALUES (NULL, 'SHADOW_OFF', :a)")
              .param("a", actor)
              .update();
          publish.run();
        });
  }

  /** A versão que estava ativa antes da atual (alvo do rollback). */
  Optional<Long> previousActive() {
    requireReady();
    return db.sql(
            "SELECT version FROM rule_set_activations WHERE action IN ('ACTIVATE', 'ROLLBACK') ORDER BY id DESC OFFSET 1 LIMIT 1")
        .query(Long.class)
        .optional();
  }

  List<Activation> activations() {
    requireReady();
    return db.sql(
            "SELECT coalesce(version, 0) AS version, action, actor, at::text FROM rule_set_activations ORDER BY id DESC LIMIT 50")
        .query(Activation.class)
        .list();
  }

  private JsonNode parse(String s) {
    try {
      return json.readTree(s);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static final class StoreUnavailableException extends RuntimeException {
    StoreUnavailableException() {
      super("banco de regras indisponível", null, false, false);
    }
  }
}
