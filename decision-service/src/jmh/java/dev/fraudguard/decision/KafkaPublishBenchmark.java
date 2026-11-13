package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.openjdk.jmh.annotations.*;

/**
 * Custo de alocação por evento publicado (rode com {@code -Pjmh.prof=gc} e leia
 * gc.alloc.rate.norm), no ritmo do serviço: ~2.000 eventos/s por thread, chaves espalhadas em 12
 * partições. Enviar o mais rápido possível encheria os lotes e esconderia o problema: a 2.000/s,
 * cada lote tem 1 ou 2 registros, e cada lote novo com LZ4 aloca os buffers do compressor.
 *
 * <p>Requer Kafka local (docker compose up -d kafka) com o tópico transactions.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 5)
@Measurement(iterations = 3, time = 10)
@Fork(1)
@State(Scope.Benchmark)
public class KafkaPublishBenchmark {

  @Param({"lz4", "none"})
  String compression;

  @Param({"5", "50"})
  int lingerMs;

  KafkaProducer<String, byte[]> producer;
  byte[] value;

  @Setup
  public void setup() {
    producer =
        new KafkaProducer<>(
            Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG,
                System.getProperty("kafka", "localhost:9092"),
                ProducerConfig.ACKS_CONFIG,
                "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG,
                true,
                ProducerConfig.LINGER_MS_CONFIG,
                lingerMs,
                ProducerConfig.COMPRESSION_TYPE_CONFIG,
                compression,
                ProducerConfig.MAX_BLOCK_MS_CONFIG,
                5000),
            new StringSerializer(),
            new ByteArraySerializer());
    producer.partitionsFor(DecisionPublisher.TOPIC);
    var tx =
        Transaction.newBuilder()
            .setTxId("tx-0123456789")
            .setCardId("card-12345")
            .setCustomerId("cust-6172")
            .setMerchantId("m-123")
            .setMcc(5411)
            .setAmountMinor(12_345)
            .setCurrency("BRL")
            .setEventTimeMs(System.currentTimeMillis())
            .setLat(-23.5)
            .setLon(-46.6)
            .setCountry("BR")
            .setDeviceId("dev-6172-1")
            .setIp("10.1.2.1")
            .setChannel(Channel.ECOMMERCE)
            .build();
    value =
        TransactionEvent.newBuilder()
            .setTx(tx)
            .setDecision(Decision.newBuilder().setTxId(tx.getTxId()).setOutcome(Outcome.APPROVE))
            .build()
            .toByteArray();
  }

  @TearDown
  public void tearDown() {
    producer.close();
  }

  @Benchmark
  public Object send() {
    var f =
        producer.send(
            new ProducerRecord<>(
                DecisionPublisher.TOPIC,
                "card-" + ThreadLocalRandom.current().nextInt(100_000),
                value));
    LockSupport.parkNanos(500_000); // ~2.000/s
    return f;
  }
}
