package dev.fraudguard.stream;

import dev.fraudguard.proto.v1.AlertType;
import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.CustomerProfile;
import dev.fraudguard.proto.v1.FraudAlert;
import dev.fraudguard.proto.v1.Outcome;
import dev.fraudguard.proto.v1.Transaction;
import dev.fraudguard.proto.v1.TransactionEvent;
import java.time.Duration;
import java.util.Locale;
import org.apache.kafka.common.serialization.Serde;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.common.utils.Bytes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.Grouped;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Materialized;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.kstream.SlidingWindows;
import org.apache.kafka.streams.kstream.Windowed;
import org.apache.kafka.streams.processor.api.FixedKeyProcessor;
import org.apache.kafka.streams.processor.api.FixedKeyProcessorContext;
import org.apache.kafka.streams.processor.api.FixedKeyRecord;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;
import org.apache.kafka.streams.state.KeyValueStore;
import org.apache.kafka.streams.state.Stores;
import org.apache.kafka.streams.state.WindowStore;

/**
 * Caminho assíncrono (design.md §3). O relógio é o <i>event time</i>: o timestamp do registro, que
 * o produtor preenche com {@code event_time_ms}.
 *
 * <ul>
 *   <li><b>velocidade</b>: {@link SlidingWindows} por cartão; um alerta por rajada;
 *   <li><b>geovelocidade</b>: última posição por cartão num state store; evento atrasado compara,
 *       mas não sobrescreve uma posição mais nova;
 *   <li><b>perfil</b>: repartição por cliente + Welford, publicado no tópico compactado.
 * </ul>
 */
public final class FraudTopology {

  public static final String TRANSACTIONS = "transactions";
  public static final String ALERTS = "fraud-alerts";
  public static final String PROFILES = "profile-updates";

  static final Serde<TransactionEvent> EVENT = ProtoSerde.of(TransactionEvent::parseFrom);
  static final Serde<Transaction> TX = ProtoSerde.of(Transaction::parseFrom);
  static final Serde<FraudAlert> ALERT = ProtoSerde.of(FraudAlert::parseFrom);
  static final Serde<CustomerProfile> PROFILE = ProtoSerde.of(CustomerProfile::parseFrom);

  /**
   * @param velocityWindow janela deslizante
   * @param velocityThreshold alerta quando a contagem passa deste valor
   * @param grace tolerância a eventos atrasados
   */
  public record Config(
      Duration velocityWindow,
      long velocityThreshold,
      Duration grace,
      double maxSpeedKmh,
      double minKm) {
    public static Config defaults() {
      return new Config(Duration.ofMinutes(10), 5, Duration.ofMinutes(1), 900, 100);
    }
  }

  public static Topology build(Config cfg) {
    var b = new StreamsBuilder();
    KStream<String, TransactionEvent> events =
        b.stream(TRANSACTIONS, Consumed.with(Serdes.String(), EVENT));
    KStream<String, Transaction> txs = events.mapValues(TransactionEvent::getTx);

    velocity(b, txs, cfg);
    geovelocity(b, txs, cfg);
    profiles(events);
    return b.build();
  }

  // ---- velocidade -------------------------------------------------------------------------------

  private static void velocity(StreamsBuilder b, KStream<String, Transaction> txs, Config cfg) {
    b.addStateStore(
        Stores.keyValueStoreBuilder(
            Stores.persistentKeyValueStore("velocity-alerted"), Serdes.String(), Serdes.Long()));
    txs.groupByKey(Grouped.with(Serdes.String(), TX))
        .windowedBy(SlidingWindows.ofTimeDifferenceAndGrace(cfg.velocityWindow(), cfg.grace()))
        .count(
            Materialized.<String, Long, WindowStore<Bytes, byte[]>>as("velocity-counts")
                .withKeySerde(Serdes.String())
                .withValueSerde(Serdes.Long()))
        .toStream()
        .filter((w, count) -> count != null && count > cfg.velocityThreshold())
        .process(() -> new VelocityAlerter(), "velocity-alerted")
        .to(ALERTS, Produced.with(Serdes.String(), ALERT));
  }

  /**
   * Uma janela deslizante gera uma atualização por evento; sem isso, cada transação da rajada
   * viraria um alerta. Alerta de novo só quando a nova janela não se sobrepõe à do último alerta.
   */
  static final class VelocityAlerter
      implements Processor<Windowed<String>, Long, String, FraudAlert> {
    private ProcessorContext<String, FraudAlert> ctx;
    private KeyValueStore<String, Long> lastAlertEnd;

    @Override
    public void init(ProcessorContext<String, FraudAlert> ctx) {
      this.ctx = ctx;
      this.lastAlertEnd = ctx.getStateStore("velocity-alerted");
    }

    @Override
    public void process(Record<Windowed<String>, Long> r) {
      String card = r.key().key();
      long start = r.key().window().start(), end = r.key().window().end();
      Long last = lastAlertEnd.get(card);
      if (last != null && last >= start) return;
      lastAlertEnd.put(card, end);
      ctx.forward(
          new Record<>(
              card,
              FraudAlert.newBuilder()
                  .setCardId(card)
                  .setType(AlertType.VELOCITY)
                  .setEventTimeMs(r.timestamp())
                  .setDetail(r.value() + " transações em " + (end - start) / 60_000 + " min")
                  .setWindowStartMs(start)
                  .setWindowEndMs(end)
                  .build(),
              r.timestamp()));
    }
  }

  // ---- geovelocidade ----------------------------------------------------------------------------

  private static void geovelocity(StreamsBuilder b, KStream<String, Transaction> txs, Config cfg) {
    b.addStateStore(
        Stores.keyValueStoreBuilder(
            Stores.persistentKeyValueStore("last-position"), Serdes.String(), TX));
    txs.filter(
            (card, tx) ->
                tx.getChannel() != Channel.ECOMMERCE && (tx.getLat() != 0 || tx.getLon() != 0))
        .processValues(() -> new GeoVelocity(cfg), "last-position")
        .filter((card, alert) -> alert != null)
        .to(ALERTS, Produced.with(Serdes.String(), ALERT));
  }

  static final class GeoVelocity implements FixedKeyProcessor<String, Transaction, FraudAlert> {
    private final Config cfg;
    private FixedKeyProcessorContext<String, FraudAlert> ctx;
    private KeyValueStore<String, Transaction> last;

    GeoVelocity(Config cfg) {
      this.cfg = cfg;
    }

    @Override
    public void init(FixedKeyProcessorContext<String, FraudAlert> ctx) {
      this.ctx = ctx;
      this.last = ctx.getStateStore("last-position");
    }

    @Override
    public void process(FixedKeyRecord<String, Transaction> r) {
      Transaction tx = r.value();
      Transaction prev = last.get(r.key());
      FraudAlert alert = null;
      if (prev != null) {
        double km = Geo.km(prev.getLat(), prev.getLon(), tx.getLat(), tx.getLon());
        long dt = tx.getEventTimeMs() - prev.getEventTimeMs();
        double speed = Geo.speedKmh(km, dt);
        if (speed > cfg.maxSpeedKmh() && km > cfg.minKm()) {
          alert =
              FraudAlert.newBuilder()
                  .setCardId(r.key())
                  .setType(AlertType.IMPOSSIBLE_TRAVEL)
                  .setEventTimeMs(tx.getEventTimeMs())
                  .setTxId(tx.getTxId())
                  .setDetail(
                      String.format(
                          Locale.ROOT,
                          "%.0f km em %.0f min (%.0f km/h)",
                          km,
                          Math.abs(dt) / 60_000.0,
                          speed))
                  .build();
        }
      }
      if (prev == null || tx.getEventTimeMs() >= prev.getEventTimeMs()) {
        last.put(
            r.key(),
            Transaction.newBuilder()
                .setTxId(tx.getTxId())
                .setLat(tx.getLat())
                .setLon(tx.getLon())
                .setEventTimeMs(tx.getEventTimeMs())
                .build());
      }
      ctx.forward(r.withValue(alert));
    }
  }

  // ---- perfil -----------------------------------------------------------------------------------

  private static void profiles(KStream<String, TransactionEvent> events) {
    events
        .filter((card, e) -> !e.getTx().getCustomerId().isEmpty())
        .map((card, e) -> KeyValue.pair(e.getTx().getCustomerId(), e))
        .groupByKey(
            Grouped.<String, TransactionEvent>as("by-customer")
                .withKeySerde(Serdes.String())
                .withValueSerde(EVENT))
        .aggregate(
            CustomerProfile::getDefaultInstance,
            (customer, e, p) ->
                Welford.add(
                    p,
                    customer,
                    e.getTx().getAmountMinor() / 100.0,
                    e.getTx().getDeviceId(),
                    // sem decisão = carga histórica (legítima por construção)
                    !e.hasDecision() || e.getDecision().getOutcome() == Outcome.APPROVE),
            Materialized.<String, CustomerProfile, KeyValueStore<Bytes, byte[]>>as("profiles")
                .withKeySerde(Serdes.String())
                .withValueSerde(PROFILE))
        .toStream()
        .to(PROFILES, Produced.with(Serdes.String(), PROFILE));
  }

  private FraudTopology() {}
}
