package dev.fraudguard.generator;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ConfusionMatrixTest {

  @Test
  void precisionRecallAndFalsePositiveRate() {
    var cm = new Report.Cm();
    for (int i = 0; i < 8; i++) cm.add(true, true); // VP
    for (int i = 0; i < 2; i++) cm.add(true, false); // FN
    for (int i = 0; i < 4; i++) cm.add(false, true); // FP
    for (int i = 0; i < 86; i++) cm.add(false, false); // VN
    assertThat(cm.precision()).isEqualTo(8.0 / 12);
    assertThat(cm.recall()).isEqualTo(0.8);
    assertThat(cm.fpr()).isEqualTo(4.0 / 90);
    assertThat(new Report.Cm().precision()).isNaN();
  }
}
