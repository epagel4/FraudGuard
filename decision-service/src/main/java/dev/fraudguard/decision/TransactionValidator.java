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

  private TransactionValidator() {}

  static void validate(Transaction tx) {
    List<String> p = new ArrayList<>(0);
    if (!ID.matcher(tx.getTxId()).matches()) p.add("txId: obrigatório, [A-Za-z0-9_-]{1,64}");
    if (!ID.matcher(tx.getCardId()).matches()) p.add("cardId: obrigatório, [A-Za-z0-9_-]{1,64}");
    if (!tx.getCustomerId().isEmpty() && !ID.matcher(tx.getCustomerId()).matches())
      p.add("customerId: [A-Za-z0-9_-]{1,64}");
    if (tx.getAmountMinor() < 0) p.add("amountMinor: não pode ser negativo");
    if (tx.getEventTimeMs() <= 0) p.add("eventTimeMs: obrigatório");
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
