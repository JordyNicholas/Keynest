package dev.keynest.manager.instance;

import dev.keynest.manager.config.KeyringProperties;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * ADR-0027 §8: with the keyring on, one API instance holds the installation claim, because the keyring file lives in
 * one instance's state directory. A second keyring-on instance waits up to 65 seconds for the claim to end, then
 * refuses to start. With the keyring off nothing is claimed and several instances may run.
 *
 * <p>
 * The claim belongs to the process: application contexts of one process that share a database share one claim, and the
 * last one to close releases it. Each claim taken raises a fence generation that every vault write checks before its
 * commit ({@link #enlistWrite()}) and every keyring job checks before it starts ({@link #holdsForJob()}). When a renewal
 * fails or is late, writes and jobs are refused and the process exits.
 */
@Component
public final class InstallationClaim {
  private static final UUID PROCESS_HOLDER = UUID.randomUUID();
  /** Claims of this process, by database URL. Guarded by itself. */
  private static final Map<String, Shared> PROCESS = new HashMap<>();

  private final JdbcTemplate jdbc;
  private final String database;
  private final ClaimHolding holding;

  private static final class Shared {
    private final ClaimHolding holding;
    private final java.util.List<JdbcTemplate> users = new java.util.ArrayList<>();

    Shared(ClaimHolding holding) {
      this.holding = holding;
    }
  }

  @Autowired
  public InstallationClaim(KeyringProperties keyring, JdbcTemplate jdbc) {
    this.jdbc = jdbc;
    if (!keyring.isEnabled()) {
      this.database = null;
      this.holding = null;
      return;
    }
    this.database = jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getURL());
    synchronized (PROCESS) {
      Shared shared = PROCESS.get(database);
      if (shared == null || shared.holding.lost()) {
        shared = new Shared(ClaimHolding.take(jdbc, PROCESS_HOLDER, ClaimHolding.Timing.PRODUCTION, System::nanoTime,
          InstallationClaim::exit));
        PROCESS.put(database, shared);
      }
      shared.users.add(jdbc);
      this.holding = shared.holding;
    }
  }

  /** For tests: a claim held apart from the process registry. */
  InstallationClaim(JdbcTemplate jdbc, ClaimHolding holding) {
    this.jdbc = jdbc;
    this.database = null;
    this.holding = holding;
  }

  /** Whether the keyring is on, so this instance holds the claim. */
  public boolean active() {
    return holding != null;
  }

  /**
   * Enlists the current read-write transaction, once, so its commit first checks the fence. A vault write calls this
   * before anything it changes is flushed; reads and work outside a transaction are not checked.
   */
  public void enlistWrite() {
    if (holding == null || !TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
      || !TransactionSynchronizationManager.isSynchronizationActive())
      return;
    for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations())
      if (synchronization instanceof Fence fence && fence.claim() == this)
        return;
    TransactionSynchronizationManager.registerSynchronization(new Fence());
  }

  /** Whether a keyring job may start; always {@code true} with the keyring off. */
  public boolean holdsForJob() {
    return holding == null || holding.holdsForJob();
  }

  @PreDestroy
  void close() {
    if (holding == null || database == null) {
      if (holding != null)
        holding.release();
      return;
    }
    synchronized (PROCESS) {
      Shared shared = PROCESS.get(database);
      if (shared == null || shared.holding != holding) {
        holding.release();
        return;
      }
      shared.users.remove(jdbc);
      if (shared.users.isEmpty()) {
        PROCESS.remove(database);
        holding.release();
      } else {
        holding.use(shared.users.get(shared.users.size() - 1));
      }
    }
  }

  /** Exits on a lost claim, unless the process is already stopping. */
  private static void exit() {
    Thread probe = new Thread(() -> {
    });
    try {
      Runtime.getRuntime().addShutdownHook(probe);
      Runtime.getRuntime().removeShutdownHook(probe);
    } catch (IllegalStateException stopping) {
      return;
    }
    Thread exit = new Thread(() -> System.exit(70), "keynest-installation-claim-exit");
    exit.start();
  }

  /** Checks the fence first, before the anchor's step and before the commit. */
  private final class Fence implements TransactionSynchronization, Ordered {
    InstallationClaim claim() {
      return InstallationClaim.this;
    }

    @Override
    public int getOrder() {
      return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void beforeCommit(boolean readOnly) {
      if (!readOnly)
        holding.verifyInTransaction(jdbc);
    }
  }
}
