package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

  AtomicLong clock = new AtomicLong(0);
  // 50 % de falha, mínimo de 10 chamadas, janela de 1.000, aberto por 1.000
  CircuitBreaker cb = new CircuitBreaker(0.5, 10, 1_000, 1_000, clock::get);

  void calls(int ok, int failed) {
    for (int i = 0; i < ok; i++) cb.onSuccess();
    for (int i = 0; i < failed; i++) cb.onFailure();
  }

  @Test
  void burstOfConcurrentTimeoutsDoesNotOpenUnderHealthyTraffic() {
    // o caso medido na Fase 4: 5 timeouts juntos no meio de tráfego saudável
    calls(200, 5);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
  }

  @Test
  void needsMinimumVolume() {
    calls(0, 9);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    calls(0, 1);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.OPEN);
  }

  @Test
  void oldFailuresLeaveTheWindow() {
    calls(10, 9);
    clock.set(1_500); // as chamadas acima saíram da janela de 1.000
    calls(10, 1);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
  }

  @Test
  void opensOnOutageThenProbesOnce() {
    calls(10, 10);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(cb.tryAcquire()).isFalse();

    clock.set(1_000);
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
    assertThat(cb.tryAcquire()).isTrue(); // a chamada de teste
    assertThat(cb.tryAcquire()).isFalse(); // as outras esperam o resultado

    cb.onFailure(); // teste falhou: abre de novo
    clock.set(1_500);
    assertThat(cb.tryAcquire()).isFalse();
    clock.set(2_000);
    assertThat(cb.tryAcquire()).isTrue();
    cb.onSuccess();
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    // janela zerada: 1 falha logo depois de fechar não reabre
    cb.onFailure();
    assertThat(cb.state()).isEqualTo(CircuitBreaker.State.CLOSED);
  }
}
