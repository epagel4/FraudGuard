package dev.fraudguard.decision;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Servidor gRPC (Netty). Cada chamada roda numa virtual thread (ADR-0001); o event loop do Netty só
 * faz I/O. A comparação com platform threads é a Fase 8.
 */
@Component
public class GrpcServer implements SmartLifecycle {

  private final Server server;
  private final ExecutorService executor;
  private final HealthStatusManager health = new HealthStatusManager();
  private volatile boolean running;

  public GrpcServer(FraudGuardProperties props, GrpcDecisionService service) {
    var t = props.threads();
    this.executor =
        "platform".equals(t.mode())
            ? Executors.newFixedThreadPool(
                t.platformPoolSize(), Thread.ofPlatform().name("grpc-", 0).factory())
            : Executors.newVirtualThreadPerTaskExecutor();
    this.server =
        NettyServerBuilder.forPort(props.grpcPort())
            .executor(executor)
            .addService(service)
            .addService(health.getHealthService())
            .build();
  }

  @Override
  public void start() {
    try {
      server.start();
      running = true;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void stop() {
    health.enterTerminalState();
    server.shutdown();
    try {
      if (!server.awaitTermination(10, TimeUnit.SECONDS)) server.shutdownNow();
    } catch (InterruptedException e) {
      server.shutdownNow();
      Thread.currentThread().interrupt();
    }
    executor.shutdown();
    running = false;
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  public int port() {
    return server.getPort();
  }
}
