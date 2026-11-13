package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Channel;
import dev.fraudguard.proto.v1.Transaction;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Validação na fronteira: a mesma regra para gRPC e REST. */
final class TransactionValidator {

  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
  private static final Pattern COUNTRY = Pattern.compile("[A-Z]{2}");

  private static final long MAX_SKEW_MS = 5 * 60_000L;
  private static final long MAX_AGE_MS = 7 * 86_400_000L;

  private TransactionValidator() {}

  static void validate(Transaction tx) {
    List<String> p = new ArrayList<>(0);
    if (!ID.matcher(tx.getTxId()).matches()) p.add("txId: obrigatório, [A-Za-z0-9_-]{1,64}");
    if (!ID.matcher(tx.getCardId()).matches()) p.add("cardId: obrigatório, [A-Za-z0-9_-]{1,64}");
    if (!tx.getCustomerId().isEmpty() && !ID.matcher(tx.getCustomerId()).matches())
      p.add("customerId: [A-Za-z0-9_-]{1,64}");
    if (tx.getAmountMinor() < 0) p.add("amountMinor: não pode ser negativo");
    // o relógio do cliente define as janelas de velocidade: fora disso, envenenaria o estado
    long now = System.currentTimeMillis();
    if (tx.getEventTimeMs() > now + MAX_SKEW_MS || tx.getEventTimeMs() < now - MAX_AGE_MS)
      p.add("eventTimeMs: obrigatório, até 5 min no futuro e 7 dias no passado");
    if (tx.getChannel() == Channel.CHANNEL_UNSPECIFIED || tx.getChannel() == Channel.UNRECOGNIZED)
      p.add("channel: POS, ECOMMERCE ou ATM");
    if (!tx.getCountry().isEmpty() && !COUNTRY.matcher(tx.getCountry()).matches())
      p.add("country: ISO 3166-1 alpha-2");
    if (tx.getLat() < -90 || tx.getLat() > 90) p.add("lat: entre -90 e 90");
    if (tx.getLon() < -180 || tx.getLon() > 180) p.add("lon: entre -180 e 180");
    if (tx.getMcc() < 0 || tx.getMcc() > 9999) p.add("mcc: entre 0 e 9999");
    if (!p.isEmpty()) throw new InvalidTransactionException(p);
  }

  static final class InvalidTransactionException extends RuntimeException {
    final List<String> problems;

    InvalidTransactionException(List<String> problems) {
      super(String.join("; ", problems), null, false, false);
      this.problems = List.copyOf(problems);
    }
  }
}
