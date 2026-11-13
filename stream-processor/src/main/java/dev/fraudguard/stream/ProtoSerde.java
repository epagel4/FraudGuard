package dev.fraudguard.stream;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;

/** Serde de protobuf: o mesmo binário que o decision-service publica. */
final class ProtoSerde {

  interface Parser<T> {
    T parse(byte[] b) throws InvalidProtocolBufferException;
  }

  static <T extends MessageLite> Serde<T> of(Parser<T> parser) {
    return Serdes.serdeFrom(
        (topic, m) -> m == null ? null : m.toByteArray(),
        (topic, b) -> {
          if (b == null) return null;
          try {
            return parser.parse(b);
          } catch (InvalidProtocolBufferException e) {
            throw new SerializationException("protobuf inválido em " + topic, e);
          }
        });
  }

  private ProtoSerde() {}
}
