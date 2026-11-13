package dev.fraudguard.generator;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Transaction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Tráfego de avaliação rotulado: fundo legítimo + cenários de fraude injetados + "falsos suspeitos"
 * legítimos, que existem para a precisão significar alguma coisa.
 *
 * <p>Cada cenário usa um cartão próprio (nenhum cartão em dois cenários), então o rótulo de cenário
 * também vale por cartão, o que permite comparar com os alertas do stream, que são por cartão.
 */
final class Scenarios {

  enum Kind {
    LEGIT(false),
    // fraudes
    CARD_TESTING(true),
    CLONED_CARD(true),
    ACCOUNT_TAKEOVER(true),
    AMOUNT_ANOMALY(true),
    BLOCKED_DEVICE(true),
    // legítimas que parecem suspeitas
    LEGIT_DOMESTIC_FLIGHT(false),
    LEGIT_BIG_PURCHASE(false),
    LEGIT_NEW_DEVICE(false),
    LEGIT_BURST(false);

    final boolean fraud;

    Kind(boolean fraud) {
      this.fraud = fraud;
    }
  }

  /**
   * {@code fraud} é o rótulo da transação; num cartão clonado, a compra legítima anterior é false.
   */
  record Labeled(Transaction tx, Kind kind, boolean fraud, int scenario) {}

  record Mix(
      int legit,
      int cardTesting,
      int cloned,
      int takeover,
      int anomaly,
      int blocked,
      int flights,
      int bigPurchases,
      int newDevices,
      int bursts) {
    static Mix standard() {
      return new Mix(120_000, 120, 150, 150, 150, 80, 200, 300, 500, 50);
    }
  }

  static final int BLOCKED_DEVICES = 50;
  static final double[][] ABROAD = {
    {38.72, -9.14}, {25.76, -80.19}, {40.42, -3.70}, {-34.60, -58.38}
  };
  static final String[] ABROAD_COUNTRY = {"PT", "US", "ES", "AR"};

  private final Synthetic gen;
  private final long from, to;
  private final List<Labeled> out = new ArrayList<>();
  private final java.util.BitSet usedCards = new java.util.BitSet();
  private long id;
  private int scenario;

  Scenarios(Synthetic gen, long fromMs, long toMs) {
    this.gen = gen;
    this.from = fromMs;
    this.to = toMs;
  }

  List<Labeled> build(Mix m) {
    var rnd = gen.rnd();
    repeat(m.cardTesting(), () -> burst(Kind.CARD_TESTING, 6 + rnd.nextInt(5), 3, 8, true));
    repeat(m.cloned(), this::cloned);
    repeat(m.takeover(), this::takeover);
    repeat(m.anomaly(), this::anomaly);
    repeat(m.blocked(), this::blocked);
    repeat(m.flights(), this::domesticFlight);
    repeat(m.bigPurchases(), this::bigPurchase);
    repeat(m.newDevices(), this::newDevice);
    repeat(m.bursts(), () -> burst(Kind.LEGIT_BURST, 6 + rnd.nextInt(2), 6, 9, false));
    // fundo só em cartões fora dos cenários: uma compra "em casa" logo depois de um voo legítimo
    // seria uma viagem impossível de verdade, e o rótulo do cenário ficaria errado
    for (int i = 0; i < m.legit(); ) {
      Transaction tx = gen.next(id++, at(0));
      if (usedCards.get(Integer.parseInt(tx.getCardId().substring(5)))) continue;
      out.add(new Labeled(tx.toBuilder().setTxId("e-" + id).build(), Kind.LEGIT, false, -1));
      i++;
    }
    out.sort(Comparator.comparingLong(l -> l.tx().getEventTimeMs()));
    return out;
  }

  private void repeat(int n, Runnable r) {
    for (int i = 0; i < n; i++) {
      r.run();
      scenario++;
    }
  }

  /** Momento aleatório na janela, deixando {@code tailMs} de folga no fim. */
  private long at(long tailMs) {
    return from + gen.rnd().nextLong(Math.max(1, to - from - tailMs));
  }

  private int freshCard() {
    int c;
    do c = gen.rnd().nextInt(gen.cards());
    while (usedCards.get(c));
    usedCards.set(c);
    return c;
  }

  private Transaction.Builder legitOf(int card, long t) {
    return gen.forCard(card, id++, t).setTxId("e-" + id);
  }

  private void add(Transaction.Builder b, Kind k, boolean fraud) {
    out.add(new Labeled(b.build(), k, fraud, scenario));
  }

  /**
   * Teste de cartão roubado (fraude) ou uso legítimo repetido (ex.: transporte, estacionamento).
   */
  private void burst(Kind k, int count, int minMinutes, int maxMinutes, boolean fraud) {
    var rnd = gen.rnd();
    int card = freshCard();
    long span = (minMinutes + rnd.nextInt(maxMinutes - minMinutes + 1)) * 60_000L;
    long start = at(span);
    String device = fraud ? "dev-ct-" + scenario : null;
    for (int i = 0; i < count; i++) {
      var b = legitOf(card, start + span * i / (count - 1));
      if (fraud) {
        b.setChannel(Channel.ECOMMERCE).setDeviceId(device).setAmountMinor(100 + rnd.nextInt(2900));
      } else {
        b.setChannel(Channel.POS).setMcc(4111).setAmountMinor(440 + rnd.nextInt(200));
      }
      add(b, k, fraud);
    }
  }

  /** Cartão clonado: compra presencial legítima em casa e, pouco depois, outra no exterior. */
  private void cloned() {
    var rnd = gen.rnd();
    int card = freshCard();
    long gap = (20 + rnd.nextInt(71)) * 60_000L;
    long t = at(gap);
    add(legitOf(card, t).setChannel(Channel.POS), Kind.CLONED_CARD, false);
    int a = rnd.nextInt(ABROAD.length);
    add(
        legitOf(card, t + gap)
            .setChannel(rnd.nextBoolean() ? Channel.POS : Channel.ATM)
            .setLat(ABROAD[a][0])
            .setLon(ABROAD[a][1])
            .setCountry(ABROAD_COUNTRY[a])
            .setDeviceId("")
            .setAmountMinor(50_000 + rnd.nextInt(250_000)),
        Kind.CLONED_CARD,
        true);
  }

  /** Conta tomada: dispositivo nunca visto e valor alto, em 1 a 3 compras online. */
  private void takeover() {
    var rnd = gen.rnd();
    int card = freshCard();
    String device = "dev-ato-" + scenario;
    long t = at(30 * 60_000L);
    for (int i = 0, n = 1 + rnd.nextInt(3); i < n; i++) {
      add(
          legitOf(card, t + i * (2 + rnd.nextInt(10)) * 60_000L)
              .setChannel(Channel.ECOMMERCE)
              .setDeviceId(device)
              .setAmountMinor(250_000 + rnd.nextInt(550_000)),
          Kind.ACCOUNT_TAKEOVER,
          true);
    }
  }

  /** Valor muito fora do padrão do cliente, no dispositivo de sempre (credencial vazada). */
  private void anomaly() {
    int card = freshCard();
    double typical = Synthetic.typical(card / 2);
    add(
        legitOf(card, at(0))
            .setChannel(Channel.ECOMMERCE)
            .setAmountMinor(Math.round(typical * (12 + gen.rnd().nextInt(14)) * 100)),
        Kind.AMOUNT_ANOMALY,
        true);
  }

  private void blocked() {
    int card = freshCard();
    add(
        legitOf(card, at(0)).setDeviceId("dev-blocked-" + gen.rnd().nextInt(BLOCKED_DEVICES)),
        Kind.BLOCKED_DEVICE,
        true);
  }

  /** Viagem de avião legítima: duas compras presenciais em capitais, a 300-700 km/h. */
  private void domesticFlight() {
    var rnd = gen.rnd();
    int card = freshCard();
    double[] home = Synthetic.home(card / 2);
    long maxGap = (to - from) / 2;
    // destino e velocidade sorteados até o voo caber na janela; nunca encurta o tempo (isso
    // transformaria um voo legítimo em viagem impossível)
    for (int attempt = 0; attempt < 100; attempt++) {
      double[] dest = Synthetic.CITIES[rnd.nextInt(Synthetic.CITIES.length)];
      if (dest == home) continue;
      long gap = Math.round(haversine(home, dest) / (300 + rnd.nextInt(400)) * 3_600_000);
      if (gap > maxGap) continue;
      long t = at(gap);
      add(legitOf(card, t).setChannel(Channel.POS), Kind.LEGIT_DOMESTIC_FLIGHT, false);
      add(
          legitOf(card, t + gap).setChannel(Channel.POS).setLat(dest[0]).setLon(dest[1]),
          Kind.LEGIT_DOMESTIC_FLIGHT,
          false);
      return;
    }
  }

  /** Compra grande e rara, mas do próprio cliente (5 a 10× o típico, dispositivo conhecido). */
  private void bigPurchase() {
    int card = freshCard();
    double typical = Synthetic.typical(card / 2);
    add(
        legitOf(card, at(0)).setAmountMinor(Math.round(typical * (5 + gen.rnd().nextInt(6)) * 100)),
        Kind.LEGIT_BIG_PURCHASE,
        false);
  }

  /** Celular novo do próprio cliente, compra de valor normal. */
  private void newDevice() {
    int card = freshCard();
    add(
        legitOf(card, at(0))
            .setChannel(Channel.ECOMMERCE)
            .setDeviceId("dev-" + (card / 2) + "-new"),
        Kind.LEGIT_NEW_DEVICE,
        false);
  }

  static double haversine(double[] a, double[] b) {
    double r = Math.PI / 180;
    double h =
        Math.pow(Math.sin((b[0] - a[0]) * r / 2), 2)
            + Math.cos(a[0] * r)
                * Math.cos(b[0] * r)
                * Math.pow(Math.sin((b[1] - a[1]) * r / 2), 2);
    return 2 * 6371 * Math.asin(Math.min(1, Math.sqrt(h)));
  }
}
