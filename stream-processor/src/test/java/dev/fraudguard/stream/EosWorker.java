package dev.fraudguard.stream;

import org.apache.kafka.streams.KafkaStreams;

/** Streams num processo à parte, para o ExactlyOnceIT matar com SIGKILL (queda de verdade). */
public final class EosWorker {
  public static void main(String[] a) throws Exception {
    var p =
        new StreamProcessorApplication.Props(a[0], "redis://unused:6379", a[1], 2, a[2], 4, false);
    var s =
        new KafkaStreams(
            FraudTopology.build(FraudTopology.Config.defaults()),
            StreamProcessorApplication.streamsConfig(p));
    s.start();
    Thread.sleep(Long.MAX_VALUE);
  }
}
