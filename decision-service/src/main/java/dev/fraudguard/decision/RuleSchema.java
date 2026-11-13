package dev.fraudguard.decision;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Migra o esquema das regras em segundo plano. O Flyway do Spring Boot rodaria no boot e derrubaria
 * o serviço com o Postgres fora; aqui, o caminho de decisão sobe e decide (as regras vêm do Kafka),
 * e só a API de regras responde 503 até o banco voltar (design.md §6).
 */
@Component
public class RuleSchema {

  private static final Logger log = LoggerFactory.getLogger(RuleSchema.class);
  private volatile boolean ready;

  public RuleSchema(DataSource ds) {
    Thread.ofVirtual()
        .name("rule-schema")
        .start(
            () -> {
              while (!ready) {
                try {
                  Flyway.configure().dataSource(ds).load().migrate();
                  ready = true;
                } catch (RuntimeException e) {
                  log.warn(
                      "banco de regras indisponível ({}); nova tentativa em 5 s", e.getMessage());
                  try {
                    Thread.sleep(5000);
                  } catch (InterruptedException ie) {
                    return;
                  }
                }
              }
            });
  }

  boolean ready() {
    return ready;
  }
}
