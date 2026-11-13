package dev.fraudguard.decision;

import dev.fraudguard.proto.v1.Decision;
import dev.fraudguard.proto.v1.DecisionServiceGrpc;
import dev.fraudguard.proto.v1.Transaction;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class GrpcDecisionService extends DecisionServiceGrpc.DecisionServiceImplBase {

  private static final Logger log = LoggerFactory.getLogger(GrpcDecisionService.class);
  private final DecisionEngine engine;
  private final DecisionMetrics metrics;

  private final long defaultDeadlineNanos;

  public GrpcDecisionService(
      DecisionEngine engine, DecisionMetrics metrics, FraudGuardProperties props) {
    this.engine = engine;
    this.defaultDeadlineNanos = props.defaultDeadline().toNanos();
    this.metrics = metrics;
  }

  @Override
  public void evaluate(Transaction tx, StreamObserver<Decision> out) {
    long t0 = System.nanoTime();
    Decision d = null;
    try {
      Deadline dl = Context.current().getDeadline();
      long deadline =
          t0 + (dl == null ? defaultDeadlineNanos : dl.timeRemaining(TimeUnit.NANOSECONDS));
      d = engine.evaluate(tx, deadline);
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
