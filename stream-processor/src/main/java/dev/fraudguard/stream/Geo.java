package dev.fraudguard.stream;

/** Mesma conta do card_features.lua do decision-service (haversine, R = 6371 km). */
final class Geo {

  static double km(double lat1, double lon1, double lat2, double lon2) {
    double r = Math.PI / 180;
    double a =
        Math.pow(Math.sin((lat2 - lat1) * r / 2), 2)
            + Math.cos(lat1 * r)
                * Math.cos(lat2 * r)
                * Math.pow(Math.sin((lon2 - lon1) * r / 2), 2);
    return 2 * 6371 * Math.asin(Math.min(1, Math.sqrt(a)));
  }

  /** Piso de 1 min, como no Lua: leituras quase simultâneas não viram velocidade infinita. */
  static double speedKmh(double km, long millis) {
    return km / (Math.max(Math.abs(millis) / 60_000.0, 1) / 60);
  }

  private Geo() {}
}
