package dev.keynest.manager.runtoken;

import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import dev.keynest.seal.SealAuthenticationException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The owners' run tokens (ADR-0043 §3): issuing, reading, ending, and moving them between data keys. Nothing here checks
 * who asks: the callers do. A token's creation, end by its owner and use each write their security event in the same
 * transaction, so none happens without its record (§6). This package sits below sign-in, whose transactions end tokens.
 */
@Service
public class RunTokens {
  public static final String PREFIX = "keynest_run_";
  /** Unexpired tokens an owner can have at once. */
  public static final int MAX_PER_OWNER = 20;
  private static final int TOKEN_BYTES = 32;
  private static final Pattern FORM = Pattern.compile(PREFIX + "[A-Za-z0-9_-]{43}");
  private static final Logger LOG = LoggerFactory.getLogger(RunTokens.class);

  /** A new token, shown to its owner once. */
  public record Issued(String token, Listed listed) {
    @Override
    public String toString() {
      return "IssuedRunToken[redacted]";
    }
  }

  /** A token as its owner sees it; {@code details} is {@code null} when they can't be opened. */
  public record Listed(UUID tokenId, RunTokenDetails details, Instant createdAt, Instant expiresAt, Instant lastUsedAt,
    long uses) {
  }

  /** A token that passed its own checks, whose row the caller's transaction holds locked. */
  public record Usable(UUID tokenId, UUID ownerId, RunTokenDetails details, Instant expiresAt) {
  }

  /** The keyring could not give the key that opens a token's details, so nothing is known about the token. */
  public static final class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Unavailable() {
      super("run token refused: its key is not available", null, false, false);
    }
  }

  /** What a pass over one owner's tokens on retiring data keys did (ADR-0026 §3). */
  public record Resealed(int moved, int deleted, int failed) {
  }

  private final RunTokenStore store;
  private final RunTokenSecrets secrets;
  private final VaultKeys keys;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();
  private final TransactionTemplate transaction;

  RunTokens(RunTokenStore store, RunTokenSecrets secrets, VaultKeys keys, SecurityEventLogger events, Clock clock,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.secrets = secrets;
    this.keys = keys;
    this.events = events;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(10);
  }

  /** The digest that identifies a presented token; empty when it doesn't have a run token's form. */
  public static Optional<byte[]> digestOf(String token) {
    return token != null && FORM.matcher(token).matches()
      ? Optional.of(sha256(token.getBytes(StandardCharsets.US_ASCII)))
      : Optional.empty();
  }

  // ---- making, seeing and ending tokens --------------------------------------------------------------------------

  /** Whether the owner already has as many unexpired tokens as allowed; the caller holds the owner lock. */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean full(UUID owner) {
    store.deleteExpired(owner, clock.instant());
    return store.all(owner).size() >= MAX_PER_OWNER;
  }

  /** Makes a token that lasts {@code days}, and its event, in the caller's transaction that holds the owner lock. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Issued issue(UUID owner, RunTokenDetails details, int days) {
    byte[] raw = new byte[TOKEN_BYTES];
    random.nextBytes(raw);
    String token = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    Arrays.fill(raw, (byte) 0);
    byte[] digest = digestOf(token).orElseThrow();
    UUID tokenId = UUID.randomUUID();
    Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    Instant expires = now.plus(days, ChronoUnit.DAYS);
    var row = new RunTokenStore.Row(tokenId, owner, digest, secrets.seal(details, owner, tokenId, digest, expires, 1),
      1, now, expires, null, 0);
    store.insert(row);
    events.recordRunToken(Action.RUN_TOKEN_CREATE, owner, tokenId);
    return new Issued(token, new Listed(tokenId, details, now, expires, null, 0));
  }

  /** The owner's unexpired tokens, newest first. */
  public List<Listed> list(UUID owner) {
    Instant now = clock.instant();
    return store.all(owner).stream().filter(row -> row.expiresAt().isAfter(now)).map(this::listed).toList();
  }

  private Listed listed(RunTokenStore.Row row) {
    RunTokenDetails details;
    try {
      details = open(row).orElse(null);
    } catch (Unavailable unopened) {
      details = null;
    }
    return new Listed(row.tokenId(), details, row.createdAt(), row.expiresAt(), row.lastUsedAt(), row.uses());
  }

  /** Ends one of the owner's tokens and records it; false when there was none. */
  public boolean revoke(UUID owner, UUID tokenId) {
    return Boolean.TRUE.equals(transaction.execute(status -> {
      if (!store.delete(owner, tokenId))
        return false;
      events.recordRunToken(Action.RUN_TOKEN_REVOKE, owner, tokenId);
      return true;
    }));
  }

  /**
   * Ends all the owner's tokens, with an event for each, in the caller's transaction that signs the owner out elsewhere
   * (ADR-0043 §5) and holds the owner lock.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void endAll(UUID owner) {
    for (UUID tokenId : store.lockAll(owner))
      if (store.delete(owner, tokenId))
        events.recordRunToken(Action.RUN_TOKEN_REVOKE, owner, tokenId);
  }

  // ---- using a token -------------------------------------------------------------------------------------------------

  /** The ID of the unexpired token with this digest, to count a use before anything else is done for it. */
  public Optional<UUID> find(byte[] digest) {
    return store.live(digest, clock.instant());
  }

  /**
   * The token with this digest, under its row lock and with its details opened. Empty when it is unknown, expired or
   * revoked, or its row is not what Keynest sealed.
   *
   * @throws Unavailable when the keyring can't give the key
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Usable> lockForUse(byte[] digest) {
    return store.lock(digest).filter(row -> row.expiresAt().isAfter(clock.instant()))
      .flatMap(row -> open(row).map(details -> new Usable(row.tokenId(), row.ownerId(), details, row.expiresAt())));
  }

  /** Counts and records one use, in the transaction that locked the token. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordUse(Usable token) {
    if (!store.used(token.tokenId(), clock.instant()))
      throw new IllegalStateException("run token gone during its use");
    events.recordRunToken(Action.RUN_TOKEN_USE, token.ownerId(), token.tokenId());
  }

  /** The details, or empty when this row is not one that Keynest sealed under the owner's own key. */
  private Optional<RunTokenDetails> open(RunTokenStore.Row row) {
    try {
      // With the keyring on, a row that names no data key of its owner is never opened (ADR-0043 §3).
      if (keys.keyringEnabled() && !keys.namesOwnDataKey(row.ownerId(), row.sealed()))
        return Optional.empty();
      return Optional.of(secrets.open(row));
    } catch (IllegalArgumentException damaged) {
      // An envelope that fails or is malformed, or details no release writes.
      return Optional.empty();
    } catch (RuntimeException unopened) {
      // Never keep the cause: it may name envelope or key details.
      throw new Unavailable();
    }
  }

  // ---- the keyring and the cleanup job -----------------------------------------------------------------------------

  /** The data keys the owner's tokens name; the caller holds the owner lock. */
  public Set<String> dataKeyIdsOf(UUID owner) {
    Set<String> named = new HashSet<>();
    store.all(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealed()).ifPresent(named::add));
    return named;
  }

  /**
   * Moves the owner's tokens off retiring data keys, one row per transaction under the owner lock. A row that fails
   * authentication under a data key that did unwrap is deleted, because nothing can open it any more; any other failure
   * keeps the row for a later pass, because an operator may be able to repair the keyring.
   */
  public Resealed resealRetiring(UUID owner) {
    int moved = 0;
    int deleted = 0;
    int failed = 0;
    for (RunTokenStore.Row listed : store.all(owner)) {
      if (!keys.namesRetiringDataKey(owner, listed.sealed()))
        continue;
      try {
        switch (transaction.execute(status -> reseal(owner, listed.tokenId()))) {
          case MOVED -> moved++;
          case DELETED -> deleted++;
          case NOTHING -> {
          }
        }
      } catch (RuntimeException failure) {
        // Never log the cause: it may name envelope details.
        failed++;
      }
    }
    if (deleted > 0)
      LOG.warn("{} run tokens were damaged and are deleted; their owners can make new ones.", deleted);
    return new Resealed(moved, deleted, failed);
  }

  private enum Reseal {
    MOVED, DELETED, NOTHING
  }

  private Reseal reseal(UUID owner, UUID tokenId) {
    if (!store.lockOwner(owner))
      return Reseal.NOTHING;
    RunTokenStore.Row row = store.find(owner, tokenId).orElse(null);
    if (row == null || !keys.namesRetiringDataKey(owner, row.sealed()))
      return Reseal.NOTHING;
    RunTokenDetails details;
    try {
      details = secrets.open(row);
    } catch (SealAuthenticationException damaged) {
      return store.delete(row) ? Reseal.DELETED : Reseal.NOTHING;
    }
    long next = row.rowVersion() + 1;
    byte[] sealed = secrets.seal(details, owner, tokenId, row.digest(), row.expiresAt(), next);
    return store.reseal(row, sealed, next) ? Reseal.MOVED : Reseal.NOTHING;
  }

  /**
   * Deletes expired tokens and, with the keyring on, tokens that name no data key of their owner (ADR-0043 §3 and §5).
   * Returns how many went. No event: the guide says so.
   */
  int removeUnusable() {
    int deleted = store.deleteExpired(clock.instant());
    if (keys.keyringEnabled())
      for (RunTokenStore.Row row : store.everyRow())
        if (!keys.namesOwnDataKey(row.ownerId(), row.sealed()) && store.delete(row))
          deleted++;
    return deleted;
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }
}
