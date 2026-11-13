package dev.fraudguard.decision;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongSupplier;

/**
 * Disjuntor do Redis por <b>taxa</b> de falha numa janela deslizante (10 baldes), com volume mínimo
 * de chamadas. Um contador de falhas seguidas não serve sob concorrência: um soluço de GC estoura 5
 * timeouts simultâneos e abriria o circuito para 2.000 decisões (medido na Fase 4).
 *
 * <p>Aberto por {@code openNanos}; depois, uma única chamada de teste (meio-aberto) decide se
 * fecha. As contagens são aproximadas sob corrida (sem lock no caminho feliz), o que basta para a
 * decisão.
 */
final class CircuitBreaker {

  enum State {
    CLOSED,
    OPEN,
    HALF_OPEN
  }

  private static final int BUCKETS = 10;

  private final double failureRate;
  private final int minCalls;
  private final long bucketNanos;
  private final long openNanos;
  private final LongSupplier clock;
  // por balde: época (índice absoluto do balde), chamadas, falhas
  private final AtomicLongArray epoch = new AtomicLongArray(BUCKETS);
  private final AtomicLongArray calls = new AtomicLongArray(BUCKETS);
  private final AtomicLongArray failures = new AtomicLongArray(BUCKETS);
  private final AtomicLong openedAt = new AtomicLong(-1);

  CircuitBreaker(
      double failureRate, int minCalls, long windowNanos, long openNanos, LongSupplier clock) {
    this.failureRate = failureRate;
    this.minCalls = minCalls;
    this.bucketNanos = Math.max(1, windowNanos / BUCKETS);
    this.openNanos = openNanos;
    this.clock = clock;
    for (int i = 0; i < BUCKETS; i++) epoch.set(i, -1);
  }

  /** true = pode chamar. No meio-aberto, só uma chamada passa até ela reportar o resultado. */
  boolean tryAcquire() {
    long at = openedAt.get();
    if (at < 0) return true;
    if (clock.getAsLong() - at < openNanos) return false;
    return openedAt.compareAndSet(at, clock.getAsLong());
  }

  void onSuccess() {
    if (openedAt.get() >= 0) {
      // chamada de teste ok: fecha e começa a janela do zero
      reset();
      openedAt.set(-1);
      return;
    }
    record(false);
  }

  void onFailure() {
    if (openedAt.get() >= 0) {
      openedAt.set(clock.getAsLong()); // teste falhou: abre de novo
      return;
    }
    record(true);
    long n = 0, f = 0, now = clock.getAsLong() / bucketNanos;
    for (int i = 0; i < BUCKETS; i++) {
      if (now - epoch.get(i) < BUCKETS) {
        n += calls.get(i);
        f += failures.get(i);
      }
    }
    if (n >= minCalls && f >= failureRate * n) openedAt.set(clock.getAsLong());
  }

  private void record(boolean failed) {
    long b = clock.getAsLong() / bucketNanos;
    int i = (int) (b % BUCKETS);
    long e = epoch.get(i);
    if (e != b && epoch.compareAndSet(i, e, b)) {
      calls.set(i, 0);
      failures.set(i, 0);
    }
    calls.incrementAndGet(i);
    if (failed) failures.incrementAndGet(i);
  }

  private void reset() {
    for (int i = 0; i < BUCKETS; i++) {
      epoch.set(i, -1);
      calls.set(i, 0);
      failures.set(i, 0);
    }
  }

  State state() {
    long at = openedAt.get();
    if (at < 0) return State.CLOSED;
    return clock.getAsLong() - at < openNanos ? State.OPEN : State.HALF_OPEN;
  }
}
