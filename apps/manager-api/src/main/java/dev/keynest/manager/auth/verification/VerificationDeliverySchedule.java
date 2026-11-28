package dev.keynest.manager.auth.verification;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/** Dedicated bounded polling after readiness, never a health/startup probe or retry of claimed work. */
final class VerificationDeliverySchedule implements AutoCloseable {
  private final VerificationDispatcher dispatcher;
  private final AtomicBoolean started = new AtomicBoolean();
  private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, action -> {
    Thread thread = new Thread(action, "keynest-verification-dispatch");
    thread.setDaemon(true);
    return thread;
  });
  VerificationDeliverySchedule(VerificationDispatcher dispatcher) {
    this.dispatcher = dispatcher;
    worker.setRemoveOnCancelPolicy(true);
  }
  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    if (!worker.isShutdown() && started.compareAndSet(false, true))
      worker.scheduleWithFixedDelay(dispatcher::dispatchOne, 1, 1, TimeUnit.SECONDS);
  }
  @Override
  public void close() {
    worker.shutdownNow();
  }
}
