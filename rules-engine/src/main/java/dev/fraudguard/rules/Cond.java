package dev.fraudguard.rules;

/**
 * Condição compilada, em lógica de três valores (Kleene): feature desconhecida dá UNKNOWN, que
 * nunca dispara a regra e não vira TRUE por negação. Devolve int para não alocar na avaliação.
 */
@FunctionalInterface
interface Cond {
  int FALSE = 0;
  int TRUE = 1;
  int UNKNOWN = 2;

  int eval(FeatureVector v);

  static int not(int t) {
    return t == UNKNOWN ? UNKNOWN : 1 - t;
  }
}
