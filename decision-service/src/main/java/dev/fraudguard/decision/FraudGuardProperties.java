package dev.fraudguard.decision;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;

/**
 * @param rules rule set carregado no boot (Fase 9 troca por banco + tópico compactado)
 * @param defaultDeadline prazo quando o cliente não manda um (gRPC deadline ou
 *     X-Request-Deadline-Ms)
 */
@ConfigurationProperties("fraudguard")
public record FraudGuardProperties(
    @DefaultValue("classpath:rules/default-ruleset.json") Resource rules,
    @DefaultValue("9090") int grpcPort,
    @DefaultValue("30ms") Duration defaultDeadline,
    @DefaultValue Redis redis,
    @DefaultValue Kafka kafka) {

  public record Kafka(
      @DefaultValue("true") boolean enabled,
      @DefaultValue("localhost:9092") String bootstrapServers) {}

  /**
   * @param timeout orçamento duro do Redis por decisão (ADR-0002)
   * @param breakerFailureRate taxa de falha (timeout ou erro) na janela que abre o circuito
   * @param breakerMinCalls chamadas mínimas na janela para avaliar a taxa
   * @param breakerOpen tempo com o circuito aberto antes de testar de novo
   */
  public record Redis(
      @DefaultValue("redis://localhost:6379") String uri,
      @DefaultValue("5ms") Duration timeout,
      @DefaultValue("0.5") double breakerFailureRate,
      @DefaultValue("50") int breakerMinCalls,
      @DefaultValue("1s") Duration breakerWindow,
      @DefaultValue("1s") Duration breakerOpen,
      @DefaultValue("500000") long blocklistCacheSize,
      @DefaultValue("5m") Duration blocklistTtl,
      @DefaultValue("30s") Duration blocklistRefresh) {}
}
