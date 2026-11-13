package dev.fraudguard.stream;

import dev.fraudguard.proto.v1.CustomerProfile;
import java.util.ArrayList;

/**
 * Perfil incremental do cliente: média e variância em uma passada (Welford), estável numericamente
 * e O(1) por evento. Dispositivos: os 50 mais recentes.
 */
final class Welford {

  static final int MAX_DEVICES = 50;

  static CustomerProfile add(CustomerProfile p, String customerId, double amount, String device) {
    long n = p.getN() + 1;
    double delta = amount - p.getMean();
    double mean = p.getMean() + delta / n;
    double m2 = p.getM2() + delta * (amount - mean);
    var b = p.toBuilder().setCustomerId(customerId).setN(n).setMean(mean).setM2(m2);
    if (!device.isEmpty()) {
      var devices = new ArrayList<>(p.getDevicesList());
      devices.remove(device);
      devices.add(device);
      if (devices.size() > MAX_DEVICES) devices.subList(0, devices.size() - MAX_DEVICES).clear();
      b.clearDevices().addAllDevices(devices);
    }
    return b.build();
  }

  private Welford() {}
}
