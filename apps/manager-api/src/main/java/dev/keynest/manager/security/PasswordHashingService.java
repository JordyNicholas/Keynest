package dev.keynest.manager.security;

import dev.keynest.seal.PasswordHasher;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Shares one non-queued password-work budget across the Manager API (#395, design §4). Signed-in work may use every
 * slot but at most {@value #PER_OWNER} per owner at a time; anonymous work may use only the unreserved slots and at
 * most {@code unauthenticated-per-client} per resolved client bucket.
 */
@Service
public final class PasswordHashingService {
  /** Two lets one owner's own racing requests proceed while no single account can take a four-slot budget. */
  static final int PER_OWNER = 2;
  private final PasswordHasher hasher;
  private final int maxConcurrent;
  private final int anonymousLimit;
  private final int perClient;
  private final Object lock = new Object();
  private final Map<UUID, Integer> owners = new HashMap<>();
  private final Map<String, Integer> clients = new HashMap<>();
  private int used;
  private int anonymous;

  public PasswordHashingService(PasswordHasher hasher, int maxConcurrent) {
    this(hasher, maxConcurrent, 1, 1);
  }

  @Autowired
  public PasswordHashingService(PasswordHasher hasher,
    @Value("${keynest.password-hashing.max-concurrent}") int maxConcurrent,
    @Value("${keynest.password-hashing.reserved-authenticated:1}") int reservedAuthenticated,
    @Value("${keynest.password-hashing.unauthenticated-per-client:1}") int unauthenticatedPerClient) {
    if (maxConcurrent < 1)
      throw new IllegalArgumentException("keynest.password-hashing.max-concurrent must be positive");
    if (reservedAuthenticated < 0 || unauthenticatedPerClient < 0)
      throw new IllegalArgumentException("keynest.password-hashing reservations must not be negative");
    this.hasher = hasher;
    this.maxConcurrent = maxConcurrent;
    // At least one slot always stays available to anonymous work, so max-concurrent=1 keeps working.
    this.anonymousLimit = maxConcurrent - Math.min(reservedAuthenticated, maxConcurrent - 1);
    this.perClient = Math.min(unauthenticatedPerClient, anonymousLimit);
  }

  public String hash(Work work, String password) {
    return withSlot(work, () -> hasher.hashPassword(password.toCharArray()));
  }

  public boolean verify(Work work, String password, String hash) {
    return withSlot(work, () -> hasher.verifyPassword(password.toCharArray(), hash));
  }

  /** Consumes a caller-owned new password even when capacity is unavailable. */
  public String hashAndClear(Work work, char[] password) {
    try {
      return withSlot(work, () -> hasher.hashPassword(password));
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
    }
  }

  /** Consumes caller-owned credentials, including when the shared work budget is full. */
  public boolean verifyAndClear(Work work, char[] password, String hash) {
    try {
      return withSlot(work, () -> hasher.verifyPassword(password, hash));
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
    }
  }

  private <T> T withSlot(Work work, Supplier<T> operation) {
    acquire(Objects.requireNonNull(work, "password work"));
    try {
      return operation.get();
    } finally {
      release(work);
    }
  }

  private void acquire(Work work) {
    synchronized (lock) {
      if (used >= maxConcurrent)
        throw busy();
      if (work.owner != null) {
        int fromOwner = owners.getOrDefault(work.owner, 0);
        if (fromOwner >= PER_OWNER)
          throw busy();
        owners.put(work.owner, fromOwner + 1);
      } else if (work.client != null) {
        int fromClient = clients.getOrDefault(work.client, 0);
        // The shared fallback bucket is not one client, so only the anonymous total bounds it.
        boolean capped = perClient > 0 && !ClientBucket.UNKNOWN.equals(work.client);
        if (anonymous >= anonymousLimit || capped && fromClient >= perClient)
          throw busy();
        clients.put(work.client, fromClient + 1);
        anonymous++;
      }
      used++;
    }
  }

  private void release(Work work) {
    synchronized (lock) {
      used--;
      if (work.owner != null) {
        int remaining = owners.get(work.owner) - 1;
        if (remaining == 0)
          owners.remove(work.owner);
        else
          owners.put(work.owner, remaining);
      } else if (work.client != null) {
        anonymous--;
        int remaining = clients.get(work.client) - 1;
        if (remaining == 0)
          clients.remove(work.client);
        else
          clients.put(work.client, remaining);
      }
    }
  }

  /** Reason of the capacity refusal; raised before any password work starts, so nothing has changed. */
  public static final String BUSY_REASON = "password operations are busy";

  private static ResponseStatusException busy() {
    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, BUSY_REASON);
  }

  /**
   * Whether a refusal is exactly this service's capacity refusal. Every other 503 (including the wrapped failures of a
   * password replacement or revocation that may already have committed) must stay an uncertain answer.
   */
  public static boolean isBusy(ResponseStatusException refused) {
    return refused.getStatusCode().value() == 503 && BUSY_REASON.equals(refused.getReason());
  }

  /** The budget a piece of password work draws from. */
  public enum Kind {
    OWNER, ANONYMOUS, STARTUP
  }

  /** Who the password work is for; decides which part of the shared budget it may use. */
  public static final class Work {
    private static final Work STARTUP = new Work(null, null);
    private final UUID owner;
    private final String client;

    private Work(UUID owner, String client) {
      this.owner = owner;
      this.client = client;
    }

    /** Work on behalf of an already resolved owner session. */
    public static Work owner(UUID owner) {
      return new Work(Objects.requireNonNull(owner, "owner"), null);
    }

    /** Work for an unauthenticated request from a controller-resolved client address. */
    public static Work anonymous(String resolvedClient) {
      return new Work(null, ClientBucket.of(resolvedClient));
    }

    /** One-time process work at startup; bounded only by the total budget. */
    public static Work startup() {
      return STARTUP;
    }

    /** Which part of the shared budget this work draws from. */
    public Kind kind() {
      return owner != null ? Kind.OWNER : client != null ? Kind.ANONYMOUS : Kind.STARTUP;
    }

    /** The resolved session owner for {@link Kind#OWNER} work; otherwise {@code null}. */
    public UUID ownerId() {
      return owner;
    }

    /** The client bucket for {@link Kind#ANONYMOUS} work; otherwise {@code null}. */
    public String clientBucket() {
      return client;
    }

    @Override
    public String toString() {
      return "Work[" + kind().name().toLowerCase(java.util.Locale.ROOT) + "]";
    }
  }
}
