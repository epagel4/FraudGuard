package dev.fraudguard.decision;

import io.lettuce.core.RedisClient;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/** Um Redis real (o mesmo da produção) compartilhado pelos testes; nada de mock do Lua. */
abstract class RedisTestSupport {

  static final GenericContainer<?> REDIS =
      new GenericContainer<>("redis:7.4.12-alpine").withExposedPorts(6379);

  static {
    REDIS.start();
  }

  static String uri(GenericContainer<?> c) {
    return "redis://" + c.getHost() + ":" + c.getMappedPort(6379);
  }

  @DynamicPropertySource
  static void redis(DynamicPropertyRegistry r) {
    r.add("fraudguard.redis.uri", () -> uri(REDIS));
    // container no Docker Desktop: a primeira chamada de cada teste pode passar de 5 ms
    r.add("fraudguard.redis.timeout", () -> "200ms");
    r.add("fraudguard.default-deadline", () -> "1s");
    r.add("fraudguard.kafka.enabled", () -> "false");
  }

  static RedisCommands<String, String> redisCli(GenericContainer<?> c) {
    return RedisClient.create(uri(c)).connect().sync();
  }

  static void awaitConnected(RedisFeatureSource s) throws InterruptedException {
    for (int i = 0; i < 100 && !s.connected(); i++) Thread.sleep(50);
    if (!s.connected()) throw new IllegalStateException("redis não conectou");
  }
}
