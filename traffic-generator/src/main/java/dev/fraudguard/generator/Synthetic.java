package dev.fraudguard.generator;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Transaction;
import java.util.SplittableRandom;

/**
 * Transações legítimas sintéticas: cada cliente tem 2 cartões, até 3 dispositivos, uma cidade-base
 * e um valor típico; os valores seguem uma lognormal ao redor dele.
 */
final class Synthetic {

  static final double[][] CITIES = {
    {-23.55, -46.63}, {-22.91, -43.17}, {-19.92, -43.94}, {-30.03, -51.23}, {-15.79, -47.88},
    {-12.97, -38.50}, {-8.05, -34.88}, {-3.73, -38.52}, {-25.43, -49.27}, {-1.46, -48.50}
  };
  static final int[] MCCS = {5411, 5812, 5912, 5999, 4111, 5541, 5311, 5732, 5651, 7011};

  private final int cards;
  private final SplittableRandom rnd;

  Synthetic(int cards, long seed) {
    this.cards = cards;
    this.rnd = new SplittableRandom(seed);
  }

  Transaction next(long id, long eventTimeMs) {
    return forCard(rnd.nextInt(cards), id, eventTimeMs).build();
  }

  /** Valor típico do cliente, em unidade da moeda: estável por cliente, entre 20 e 420. */
  static double typical(int customer) {
    return 20 + Math.floorMod(customer * 2654435761L, 400);
  }

  static double[] home(int customer) {
    return CITIES[customer % CITIES.length];
  }

  int cards() {
    return cards;
  }

  SplittableRandom rnd() {
    return rnd;
  }

  /** Transação legítima do cartão: valor lognormal em torno do típico, dispositivo conhecido. */
  Transaction.Builder forCard(int card, long id, long eventTimeMs) {
    int customer = card / 2;
    long cents =
        Math.max(100, Math.round(typical(customer) * Math.exp(rnd.nextGaussian() * 0.6) * 100));
    double[] city = home(customer);
    Channel ch =
        rnd.nextInt(10) < 6 ? Channel.ECOMMERCE : (rnd.nextInt(10) < 9 ? Channel.POS : Channel.ATM);
    return Transaction.newBuilder()
        .setTxId("g-" + id)
        .setCardId("card-" + card)
        .setCustomerId("cust-" + customer)
        .setMerchantId("m-" + rnd.nextInt(20_000))
        .setMcc(MCCS[rnd.nextInt(MCCS.length)])
        .setAmountMinor(cents)
        .setCurrency("BRL")
        .setEventTimeMs(eventTimeMs)
        .setLat(city[0] + rnd.nextDouble(-0.05, 0.05))
        .setLon(city[1] + rnd.nextDouble(-0.05, 0.05))
        .setCountry("BR")
        .setDeviceId("dev-" + customer + "-" + rnd.nextInt(3))
        .setIp("10." + (customer % 250) + "." + rnd.nextInt(250) + ".1")
        .setChannel(ch);
  }
}
