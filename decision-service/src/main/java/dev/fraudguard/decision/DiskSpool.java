package dev.fraudguard.decision;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Buffer local em disco para eventos que o Kafka não aceitou (Q4 do design). Segmentos append-only
 * ({@code <n>.spool}), cada registro como [event time][tamanho][chave][tamanho][valor]. Limitado em
 * bytes: cheio, o evento é descartado e contado, nunca bloqueia a decisão.
 *
 * <p>Thread-safe por sincronização simples: só é usado quando o Kafka já falhou, fora do caminho
 * normal.
 */
final class DiskSpool {

  record Entry(long timestampMs, String key, byte[] value) {}

  private final Path dir;
  private final long maxBytes;
  private final long segmentBytes;
  private FileChannel current;
  private long currentIndex;
  private long totalBytes;

  DiskSpool(Path dir, long maxBytes, long segmentBytes) {
    this.dir = dir;
    this.maxBytes = maxBytes;
    this.segmentBytes = segmentBytes;
    try {
      Files.createDirectories(dir);
      // sobrevive a restart: o que ficou de uma execução anterior ainda vai ser enviado
      for (Path p : segments()) {
        totalBytes += Files.size(p);
        currentIndex = Math.max(currentIndex, index(p));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * @return false se o spool está cheio (evento descartado)
   */
  synchronized boolean append(long timestampMs, String key, byte[] value) {
    byte[] k = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    int size = 16 + k.length + value.length;
    if (totalBytes + size > maxBytes) return false;
    try {
      if (current == null || current.size() >= segmentBytes) roll();
      var buf =
          ByteBuffer.allocate(size)
              .putLong(timestampMs)
              .putInt(k.length)
              .put(k)
              .putInt(value.length)
              .put(value)
              .flip();
      while (buf.hasRemaining()) current.write(buf);
      totalBytes += size;
      return true;
    } catch (IOException e) {
      return false; // disco com problema: mesma política de spool cheio
    }
  }

  private void roll() throws IOException {
    if (current != null) current.close();
    currentIndex++;
    current =
        FileChannel.open(
            dir.resolve(currentIndex + ".spool"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND);
  }

  /**
   * Entrega o segmento mais antigo a {@code send} e, se ele não lançar, apaga o segmento. O lock
   * cobre só a leitura e a remoção: um {@link #append} (caminho de falha de uma requisição) nunca
   * espera o Kafka. Uma única thread drena.
   *
   * @return quantos eventos foram drenados (0 = spool vazio)
   */
  int drainOldest(Consumer<List<Entry>> send) throws IOException {
    Path oldest;
    List<Entry> entries;
    synchronized (this) {
      List<Path> segs = segments();
      if (segs.isEmpty()) return 0;
      oldest = segs.get(0);
      if (current != null && index(oldest) == currentIndex) {
        current.close(); // não lê um arquivo sendo escrito: o próximo append abre outro
        current = null;
      }
      entries = read(oldest);
    }
    send.accept(entries); // lança se o Kafka não confirmar: o segmento fica para a próxima
    synchronized (this) {
      totalBytes -= Files.size(oldest);
      Files.delete(oldest);
    }
    return entries.size();
  }

  synchronized long bytes() {
    return totalBytes;
  }

  private static List<Entry> read(Path p) throws IOException {
    var out = new ArrayList<Entry>();
    try (var in = new DataInputStream(new java.io.BufferedInputStream(Files.newInputStream(p)))) {
      while (true) {
        long ts;
        int kl;
        try {
          ts = in.readLong();
          kl = in.readInt();
        } catch (EOFException e) {
          break; // fim, ou cauda truncada por uma queda no meio da escrita
        }
        byte[] k = in.readNBytes(kl);
        int vl = in.readInt();
        byte[] v = in.readNBytes(vl);
        if (k.length != kl || v.length != vl) break; // cauda truncada por queda: ignora
        out.add(new Entry(ts, new String(k, java.nio.charset.StandardCharsets.UTF_8), v));
      }
    }
    return out;
  }

  private List<Path> segments() throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(p -> p.toString().endsWith(".spool"))
          .sorted(java.util.Comparator.comparingLong(DiskSpool::index))
          .toList();
    }
  }

  private static long index(Path p) {
    String n = p.getFileName().toString();
    return Long.parseLong(n.substring(0, n.length() - ".spool".length()));
  }
}
