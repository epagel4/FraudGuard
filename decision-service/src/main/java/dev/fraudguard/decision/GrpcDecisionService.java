package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.DecisionServiceGrpc;
import dev.fraudguard.proto.v1.Transaction;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class GrpcDecisionService extends DecisionServiceGrpc.DecisionServiceImplBase {

  private static final Logger log = LoggerFactory.getLogger(GrpcDecisionService.class);
  private final DecisionEngine engine;
  private final DecisionMetrics metrics;

  public GrpcDecisionService(DecisionEngine engine, DecisionMetrics metrics) {
    this.engine = engine;
    this.metrics = metrics;
  }

  @Override
  public void evaluate(Transaction tx, StreamObserver<Decision> out) {
    long t0 = System.nanoTime();
    Decision d = null;
    try {
      d = engine.evaluate(tx);
      out.onNext(d);
      out.onCompleted();
    } catch (TransactionValidator.InvalidTransactionException e) {
      out.onError(Status.INVALID_ARGUMENT.withDescription(e.getMessage()).asRuntimeException());
    } catch (RuntimeException e) {
      log.error("falha ao avaliar {}", tx.getTxId(), e);
      out.onError(Status.INTERNAL.withDescription("erro interno").asRuntimeException());
    } finally {
      metrics.record("grpc", d, t0);
    }
  }
}
