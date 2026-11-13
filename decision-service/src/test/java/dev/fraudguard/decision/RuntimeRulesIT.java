package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Critério de aceite: uma regra nova fica ativa sem restart. Ciclo completo contra TimescaleDB,
 * Kafka e Redis reais: criar → montar snapshot → ativar → a decisão muda → shadow (não muda a
 * resposta) → promover → rollback → uma instância nova já começa com o ativo.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"fraudguard.grpc-port=0", "fraudguard.admin.token=test-token-123"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RuntimeRulesIT extends RedisTestSupport {

  static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");
  static final PostgreSQLContainer<?> PG =
      new PostgreSQLContainer<>(
          DockerImageName.parse("timescale/timescaledb:2.17.2-pg17")
              .asCompatibleSubstituteFor("postgres"));

  static {
    KAFKA.start();
    PG.start();
  }

  @DynamicPropertySource
  static void infra(DynamicPropertyRegistry r) {
    r.add("fraudguard.kafka.enabled", () -> "true");
    r.add("fraudguard.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    r.add("spring.datasource.url", PG::getJdbcUrl);
    r.add("spring.datasource.username", PG::getUsername);
    r.add("spring.datasource.password", PG::getPassword);
  }

  @Autowired TestRestTemplate rest;
  @Autowired DecisionEngine engine;
  @Autowired RedisFeatureSource state;
  @Autowired RuleSchema schema;
  @Autowired MeterRegistry registry;
  final ObjectMapper json = new ObjectMapper();

  @BeforeAll
  void ready() throws Exception {
    awaitConnected(state);
    await(schema::ready, "migração do banco");
  }

  static void await(Supplier<Boolean> cond, String what) throws InterruptedException {
    for (int i = 0; i < 200 && !cond.get(); i++) Thread.sleep(50);
    assertThat(cond.get()).as(what).isTrue();
  }

  HttpHeaders admin() {
    var h = new HttpHeaders();
    h.setBearerAuth("test-token-123");
    h.set("X-Actor", "analyst@test");
    h.setContentType(MediaType.APPLICATION_JSON);
    return h;
  }

  ResponseEntity<JsonNode> call(HttpMethod m, String path, Object body, HttpHeaders h) {
    return rest.exchange(path, m, new HttpEntity<>(body, h), JsonNode.class);
  }

  JsonNode post(String path, Object body) {
    var r = call(HttpMethod.POST, path, body, admin());
    assertThat(r.getStatusCode().is2xxSuccessful()).as(path + " → " + r.getBody()).isTrue();
    return r.getBody();
  }

  static Transaction tx(long amountMinor) {
    String id = UUID.randomUUID().toString();
    return Transaction.newBuilder()
        .setTxId("tx-" + id)
        .setCardId("card-" + id)
        .setAmountMinor(amountMinor)
        .setEventTimeMs(System.currentTimeMillis())
        .setChannel(Channel.ECOMMERCE)
        .build();
  }

  Decision decide(long amountMinor) {
    return engine.evaluate(tx(amountMinor), System.nanoTime() + 1_000_000_000L);
  }

  static final String MID_AMOUNT =
      """
      {"id": "mid-amount", "description": "teste de runtime",
       "when": {"gt": [{"f": "tx.amount"}, {"v": 1000}]},
       "then": {"points": %d, "reason": "valor {tx.amount} acima de 1000"}}
      """;

  /** Cria um rule set com as regras do default + mid-amount (versão dada). */
  long ruleSetWith(int midAmountVersion) throws Exception {
    var defaults = json.readTree(getClass().getResourceAsStream("/rules/default-ruleset.json"));
    var refs = json.createArrayNode();
    for (JsonNode r : defaults.path("rules")) {
      if (call(HttpMethod.GET, "/v1/rules/" + r.path("id").asText(), null, admin()).getStatusCode()
          == HttpStatus.NOT_FOUND) {
        post("/v1/rules", r.toString());
      }
      refs.addObject().put("id", r.path("id").asText());
    }
    refs.addObject().put("id", "mid-amount").put("version", midAmountVersion);
    var body = json.createObjectNode();
    body.set("thresholds", defaults.path("thresholds"));
    body.set("rules", refs);
    return post("/v1/rule-sets", body).path("version").asLong();
  }

  @Test
  void ruleLifecycleWithoutRestart() throws Exception {
    // antes: valor de 1.500 não dispara nada
    assertThat(decide(150_000).getOutcome()).isEqualTo(Outcome.APPROVE);

    // cria a regra (v1, 700 pontos = DENY) e um rule set com ela, e ativa
    assertThat(post("/v1/rules", MID_AMOUNT.formatted(700)).path("version").asInt()).isEqualTo(1);
    long v1 = ruleSetWith(1);
    post("/v1/rule-sets/" + v1 + "/activate", null);
    await(() -> engine.rules().active().version() == v1, "ativação de v" + v1);

    // mesma transação, mesmo processo, sem restart: agora DENY, com o motivo novo
    Decision denied = decide(150_000);
    assertThat(denied.getOutcome()).isEqualTo(Outcome.DENY);
    assertThat(denied.getRuleSetVersion()).isEqualTo(v1);
    assertThat(denied.getReasonsList()).extracting("ruleId").contains("mid-amount");

    // v2 da regra (100 pontos) em shadow: a resposta continua vindo do ativo
    assertThat(post("/v1/rules", MID_AMOUNT.formatted(100)).path("version").asInt()).isEqualTo(2);
    long v2 = ruleSetWith(2);
    post("/v1/rule-sets/" + v2 + "/shadow", null);
    await(
        () -> engine.rules().shadow() != null && engine.rules().shadow().version() == v2,
        "shadow v" + v2);
    double before = shadowCount("DENY", "APPROVE");
    Transaction t = tx(150_000);
    assertThat(engine.evaluate(t, System.nanoTime() + 1_000_000_000L).getOutcome())
        .isEqualTo(Outcome.DENY);
    assertThat(shadowCount("DENY", "APPROVE")).isEqualTo(before + 1);
    // e o evento publicado carrega a decisão do shadow, para análise fora do caminho
    TransactionEvent ev = awaitEvent(t.getTxId());
    assertThat(ev.getDecision().getOutcome()).isEqualTo(Outcome.DENY);
    assertThat(ev.getShadow().getOutcome()).isEqualTo(Outcome.APPROVE);
    assertThat(ev.getShadow().getRuleSetVersion()).isEqualTo(v2);

    // promover o shadow: v2 ativo, shadow desligado
    post("/v1/rule-sets/" + v2 + "/activate", null);
    await(
        () -> engine.rules().active().version() == v2 && engine.rules().shadow() == null,
        "promoção de v" + v2);
    assertThat(decide(150_000).getOutcome()).isEqualTo(Outcome.APPROVE);

    // rollback: volta para v1
    assertThat(post("/v1/rule-sets/rollback", null).path("active").asLong()).isEqualTo(v1);
    await(() -> engine.rules().active().version() == v1, "rollback para v" + v1);
    assertThat(decide(150_000).getOutcome()).isEqualTo(Outcome.DENY);

    // trilha de auditoria, da mais recente para a mais antiga
    var trail = call(HttpMethod.GET, "/v1/rule-sets/activations", null, admin()).getBody();
    assertThat(trail.findValuesAsText("action"))
        .startsWith("ROLLBACK", "ACTIVATE", "SHADOW", "ACTIVATE");
    assertThat(trail.findValuesAsText("actor")).containsOnly("analyst@test");

    // uma instância nova lê o tópico compactado e já começa com v1, sem consultar o banco
    try (var second =
        new SpringApplicationBuilder(DecisionServiceApplication.class)
            .properties(
                "server.port=0",
                "fraudguard.grpc-port=0",
                "fraudguard.kafka.bootstrap-servers=" + KAFKA.getBootstrapServers(),
                "fraudguard.redis.uri=" + uri(REDIS),
                "spring.datasource.url=jdbc:postgresql://localhost:1/nada")
            .run()) {
      assertThat(second.getBean(DecisionEngine.class).rules().active().version()).isEqualTo(v1);
    }
  }

  @Test
  void adminApiIsProtectedAndValidates() {
    var noAuth = new HttpHeaders();
    noAuth.setContentType(MediaType.APPLICATION_JSON);
    assertThat(call(HttpMethod.POST, "/v1/rules", MID_AMOUNT.formatted(1), noAuth).getStatusCode())
        .isEqualTo(HttpStatus.UNAUTHORIZED);

    var wrong = admin();
    wrong.setBearerAuth("test-token-124");
    assertThat(call(HttpMethod.GET, "/v1/rule-sets/current", null, wrong).getStatusCode())
        .isEqualTo(HttpStatus.UNAUTHORIZED);

    var noActor = admin();
    noActor.remove("X-Actor");
    assertThat(call(HttpMethod.POST, "/v1/rules", MID_AMOUNT.formatted(1), noActor).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);

    // regra inválida: 400 com o caminho JSON de cada erro (o mesmo validador do motor)
    var bad =
        call(
            HttpMethod.POST,
            "/v1/rules",
            """
        {"id": "bad-rule", "when": {"gt": [{"f": "tx.country"}, {"v": 1}]}, "then": {"points": 5000}}
        """,
            admin());
    assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(bad.getBody().findValuesAsText("path")).contains("$.when.gt", "$.then.points");

    assertThat(call(HttpMethod.POST, "/v1/rule-sets/999/activate", null, admin()).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
  }

  double shadowCount(String active, String shadow) {
    var c =
        registry.find("fraudguard.shadow").tag("active", active).tag("shadow", shadow).counter();
    return c == null ? 0 : c.count();
  }

  TransactionEvent awaitEvent(String txId) throws Exception {
    try (var c =
        new KafkaConsumer<>(
            Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG,
                KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG,
                "it-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest"),
            new StringDeserializer(),
            new ByteArrayDeserializer())) {
      c.subscribe(List.of(DecisionPublisher.TOPIC));
      long deadline = System.currentTimeMillis() + 30_000;
      while (System.currentTimeMillis() < deadline) {
        for (var r : c.poll(Duration.ofMillis(500))) {
          var e = TransactionEvent.parseFrom(r.value());
          if (e.getTx().getTxId().equals(txId)) return e;
        }
      }
    }
    throw new AssertionError("evento " + txId + " não publicado");
  }
}
