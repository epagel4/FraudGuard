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
    @DefaultValue Threads threads,
    @DefaultValue("30ms") Duration defaultDeadline,
    @DefaultValue Redis redis,
    @DefaultValue Kafka kafka,
    @DefaultValue Admin admin) {

  /**
   * @param token segredo da API de regras ({@code Authorization: Bearer ...}); vazio = API
   *     desligada (404). Em produção vem de um secret, nunca do repositório.
   */
  /**
   * Fase 8: {@code virtual} (uma virtual thread por chamada) ou {@code platform} (pool fixo de
   * {@code platformPoolSize}). No REST, combine com {@code spring.threads.virtual.enabled} e {@code
   * server.tomcat.threads.max}.
   */
  public record Threads(
      @DefaultValue("virtual") String mode, @DefaultValue("200") int platformPoolSize) {}

  public record Admin(@DefaultValue("") String token) {}

  /**
   * @param compression e {@code lingerMs}: medidos na Fase 7 (KafkaPublishBenchmark, a 2.000
   *     eventos/s). Com lz4 e linger de 5 ms, cada lote tem 1 ou 2 registros e abre um compressor
   *     novo: 102.699 B alocados por evento, ~85 % de toda a alocação do serviço. Sem compressão e
   *     com 50 ms: 1.407 B. O evento (~250 B) não ganha com compressão, e o caminho é assíncrono.
   * @param spoolMaxBytes limite do spool local com o Kafka fora (256 MB ≈ 1 milhão de eventos)
   */
  public record Kafka(
      @DefaultValue("true") boolean enabled,
      @DefaultValue("localhost:9092") String bootstrapServers,
      @DefaultValue("none") String compression,
      @DefaultValue("50") int lingerMs,
      @DefaultValue("${java.io.tmpdir}/fraudguard-spool") String spoolDir,
      @DefaultValue("268435456") long spoolMaxBytes,
      @DefaultValue("20s") java.time.Duration deliveryTimeout) {}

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
