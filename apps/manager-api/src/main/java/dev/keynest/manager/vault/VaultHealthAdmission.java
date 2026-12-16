package dev.keynest.manager.vault;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * ADR-0028 §3: per instance, one health check at a time per owner and {@value #INSTANCE_SLOTS} in total, a resource cap
 * in the manner of the export guard's single slot. A request over either is refused at once, never queued.
 */
@Component
public class VaultHealthAdmission {
  static final int INSTANCE_SLOTS = 2;
  private final Semaphore slots = new Semaphore(INSTANCE_SLOTS);
  private final Set<UUID> owners = ConcurrentHashMap.newKeySet();

  public Lease acquire(UUID owner) {
    Objects.requireNonNull(owner, "owner");
    if (!owners.add(owner))
      throw new Busy();
    if (!slots.tryAcquire()) {
      owners.remove(owner);
      throw new Busy();
    }
    return new Lease(owner);
  }

  public final class Lease implements AutoCloseable {
    private final UUID owner;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Lease(UUID owner) {
      this.owner = owner;
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        slots.release();
        owners.remove(owner);
      }
    }
  }

  /** The owner already has a check running on this instance, or the instance has no free slot. */
  public static final class Busy extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Busy() {
      super("vault health check busy", null, false, false);
    }
  }
}
