package dev.fraudguard.decision;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.io.Resource;

/**
 * @param rules rule set carregado no boot (Fase 9 troca por banco + tópico compactado)
 * @param blockedDevices lista de bloqueio local (Fase 9: gerida pela API de regras)
 */
@ConfigurationProperties("fraudguard")
public record FraudGuardProperties(
    @DefaultValue("classpath:rules/default-ruleset.json") Resource rules,
    @DefaultValue("9090") int grpcPort,
    @DefaultValue Set<String> blockedDevices,
    @DefaultValue Set<String> blockedIps) {}
