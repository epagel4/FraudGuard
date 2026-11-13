package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Latência no servidor (sem a rede), por protocolo e decisão; histograma para p99 no Prometheus.
 */
@Component
public class DecisionMetrics {

  private final MeterRegistry registry;
  private final ConcurrentMap<String, Timer> timers = new ConcurrentHashMap<>();

  public DecisionMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  void record(String protocol, Decision d, long startNanos) {
    String outcome = d == null ? "ERROR" : d.getOutcome().name();
    timers
        .computeIfAbsent(
            protocol + '|' + outcome,
            k ->
                Timer.builder("fraudguard.decision")
                    .tag("protocol", protocol)
                    .tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(registry))
        .record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
  }
}
