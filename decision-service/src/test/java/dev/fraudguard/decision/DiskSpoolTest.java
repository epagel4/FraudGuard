package dev.fraudguard.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiskSpoolTest {

  @TempDir Path dir;

  static byte[] v(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  List<DiskSpool.Entry> drainAll(DiskSpool s) throws Exception {
    var out = new ArrayList<DiskSpool.Entry>();
    while (s.drainOldest(out::addAll) > 0) {}
    return out;
  }

  @Test
  void drainsInOrderAcrossSegmentsWithEventTime() throws Exception {
    var s = new DiskSpool(dir, 1 << 20, 64); // segmentos minúsculos: força vários arquivos
    for (int i = 0; i < 20; i++)
      assertThat(s.append(1000L + i, "card-" + i, v("event-" + i))).isTrue();
    var out = drainAll(s);
    assertThat(out)
        .extracting(DiskSpool.Entry::key)
        .containsExactly(
            java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> "card-" + i)
                .toArray(String[]::new));
    assertThat(out.get(7).timestampMs()).isEqualTo(1007L);
    assertThat(new String(out.get(7).value(), StandardCharsets.UTF_8)).isEqualTo("event-7");
    assertThat(s.bytes()).isZero();
  }

  @Test
  void fullSpoolRejectsInsteadOfBlocking() {
    var s = new DiskSpool(dir, 100, 1 << 20);
    assertThat(s.append(1, "k", new byte[50])).isTrue();
    assertThat(s.append(1, "k", new byte[50])).isFalse(); // 2 × (16 + 1 + 50) > 100
  }

  @Test
  void failedSendKeepsTheSegment() throws Exception {
    var s = new DiskSpool(dir, 1 << 20, 1 << 20);
    s.append(1, "k", v("x"));
    assertThatThrownBy(
            () ->
                s.drainOldest(
                    e -> {
                      throw new IllegalStateException("kafka fora");
                    }))
        .hasMessage("kafka fora");
    assertThat(drainAll(s)).hasSize(1);
  }

  @Test
  void survivesRestartAndIgnoresTruncatedTail() throws Exception {
    var s = new DiskSpool(dir, 1 << 20, 1 << 20);
    s.append(1, "a", v("1"));
    s.append(2, "b", v("2"));
    // queda no meio de uma escrita: bytes soltos no fim do segmento
    try (var list = Files.list(dir)) {
      Files.write(list.findFirst().orElseThrow(), new byte[] {0, 0, 0}, StandardOpenOption.APPEND);
    }
    var reopened = new DiskSpool(dir, 1 << 20, 1 << 20);
    assertThat(drainAll(reopened)).extracting(DiskSpool.Entry::key).containsExactly("a", "b");
  }
}
