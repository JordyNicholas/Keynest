package dev.keynest.manager.auth;

import dev.keynest.manager.config.LoginThrottleProperties;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Bounded process-local sign-in admission (#298, #395). Failures count per (identity, client bucket) and per
 * identity across all clients. The identity-wide cooldown refuses only clients that are not known for that identity;
 * a client becomes known after a successful sign-in from the same bucket. See
 * docs/design/login-availability/DESIGN.md.
 */
@Component
public class LoginAttemptLimiter {
  /** Bucket used when the caller has no resolved client; never becomes known. */
  public static final String UNKNOWN_CLIENT = "unknown-peer";
  static final int MAX_MARKERS_PER_IDENTITY = 8;
  private static final int MAX_IN_FLIGHT_PER_IDENTITY = 2;

  private final Map<String, Entry> pairs = new HashMap<>();
  private final Map<String, Entry> identities = new HashMap<>();
  private final Map<String, Long> known = new HashMap<>();
  private final Map<String, LinkedHashMap<String, Boolean>> markersByIdentity = new HashMap<>();
  private final SecretKey identityKey;
  private final int failureLimit;
  private final int maxEntries;
  private final int maxKnownClients;
  private final long windowNanos;
  private final long cooldownNanos;
  private final long knownTtlNanos;
  private final LongSupplier clock;
  private long lastPrune;
  private boolean pruned;
  private long lastKnownPrune;
  private boolean knownPruned;

  @Autowired
  public LoginAttemptLimiter(LoginThrottleProperties properties) {
    this(properties, System::nanoTime);
  }

  LoginAttemptLimiter(LoginThrottleProperties properties, LongSupplier clock) {
    bounded(properties.getFailureLimit(), 1, 100);
    bounded(properties.getWindowSeconds(), 1, 3600);
    bounded(properties.getCooldownSeconds(), 1, 3600);
    bounded(properties.getMaxEntries(), 1, 100_000);
    bounded(properties.getKnownClientTtlSeconds(), 0, 7_776_000);
    bounded(properties.getMaxKnownClients(), 1, 100_000);
    failureLimit = properties.getFailureLimit();
    maxEntries = properties.getMaxEntries();
    maxKnownClients = properties.getMaxKnownClients();
    windowNanos = TimeUnit.SECONDS.toNanos(properties.getWindowSeconds());
    cooldownNanos = TimeUnit.SECONDS.toNanos(properties.getCooldownSeconds());
    knownTtlNanos = TimeUnit.SECONDS.toNanos(properties.getKnownClientTtlSeconds());
    this.clock = clock;
    byte[] key = new byte[32];
    try {
      new SecureRandom().nextBytes(key);
      identityKey = new SecretKeySpec(key, "HmacSHA256");
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /** Admission without a resolved client: every such caller shares one unknown bucket. */
  public Attempt begin(String normalizedIdentifier) {
    return begin(normalizedIdentifier, UNKNOWN_CLIENT);
  }

  public Attempt begin(String normalizedIdentifier, String resolvedClient) {
    if (normalizedIdentifier == null || normalizedIdentifier.isBlank()
      || normalizedIdentifier.length() > UserAccount.EMAIL_MAX_LENGTH) {
      throw new IllegalArgumentException("Invalid login identifier");
    }
    String bucket = bucket(resolvedClient);
    String identity = key(normalizedIdentifier);
    String pair = key(normalizedIdentifier + '\0' + bucket);
    synchronized (this) {
      long now = clock.getAsLong();
      boolean isKnown = isKnown(identity, pair, bucket, now);
      Entry pairEntry = current(pairs, pair, now);
      Entry identityEntry = current(identities, identity, now);
      if (pairEntry != null && pairEntry.active > 0)
        throw limited(1);
      if (pairEntry != null && pairEntry.cooling)
        throw limited(seconds(cooldownNanos - elapsed(now, pairEntry.blockedAt)));
      if (!isKnown && identityEntry != null && identityEntry.cooling)
        throw limited(seconds(cooldownNanos - elapsed(now, identityEntry.blockedAt)));
      if (identityEntry != null
        && (identityEntry.active >= MAX_IN_FLIGHT_PER_IDENTITY || !isKnown && identityEntry.activeUnknown >= 1))
        throw limited(1);
      if (full(pairEntry, identityEntry)) {
        prune(now);
        // Known clients stay admitted when a table is full; their entries are bounded by the marker table.
        if (!isKnown && full(pairEntry, identityEntry))
          throw limited(1);
      }
      if (pairEntry == null) {
        pairEntry = new Entry();
        pairs.put(pair, pairEntry);
      }
      if (identityEntry == null) {
        identityEntry = new Entry();
        identities.put(identity, identityEntry);
      }
      pairEntry.active++;
      identityEntry.active++;
      if (!isKnown)
        identityEntry.activeUnknown++;
      return new Attempt(identity, pair, bucket, pairEntry, identityEntry, isKnown);
    }
  }

  /** Pair and identity tables are each bounded by max-entries. */
  private boolean full(Entry pairEntry, Entry identityEntry) {
    return pairEntry == null && pairs.size() >= maxEntries || identityEntry == null && identities.size() >= maxEntries;
  }

  private Entry current(Map<String, Entry> table, String key, long now) {
    Entry entry = table.get(key);
    if (entry != null && expired(entry, now)) {
      table.remove(key);
      return null;
    }
    if (entry != null)
      endElapsedCooldown(entry, now);
    return entry;
  }

  /** A cooldown whose time is up ends even while an attempt is still in flight on the entry. */
  private void endElapsedCooldown(Entry entry, long now) {
    if (entry.cooling && elapsed(now, entry.blockedAt) >= cooldownNanos) {
      entry.cooling = false;
      entry.failures = 0;
    }
  }

  private boolean isKnown(String identity, String pair, String bucket, long now) {
    if (UNKNOWN_CLIENT.equals(bucket))
      return false;
    Long since = known.get(pair);
    if (since == null)
      return false;
    if (elapsed(now, since) >= knownTtlNanos) {
      forget(identity, pair);
      return false;
    }
    return true;
  }

  private void remember(String identity, String pair, String bucket, long now) {
    if (knownTtlNanos == 0 || UNKNOWN_CLIENT.equals(bucket))
      return;
    LinkedHashMap<String, Boolean> markers = markersByIdentity.get(identity);
    if (known.containsKey(pair)) {
      known.put(pair, now);
      markers.remove(pair);
      markers.put(pair, Boolean.TRUE);
      return;
    }
    if (markers != null && markers.size() >= MAX_MARKERS_PER_IDENTITY) {
      // Size-neutral replacement of this identity's oldest marker is always allowed.
      Iterator<String> oldest = markers.keySet().iterator();
      known.remove(oldest.next());
      oldest.remove();
    } else {
      if (known.size() >= maxKnownClients)
        pruneKnown(now);
      if (known.size() >= maxKnownClients)
        return; // A full marker table stops adding markers; it never refuses a sign-in.
      markers = markersByIdentity.get(identity); // Pruning may have removed this identity's list.
    }
    if (markers == null) {
      markers = new LinkedHashMap<>();
      markersByIdentity.put(identity, markers);
    }
    markers.put(pair, Boolean.TRUE);
    known.put(pair, now);
  }

  private void forget(String identity, String pair) {
    known.remove(pair);
    LinkedHashMap<String, Boolean> markers = markersByIdentity.get(identity);
    if (markers != null) {
      markers.remove(pair);
      if (markers.isEmpty())
        markersByIdentity.remove(identity);
    }
  }

  private void pruneKnown(long now) {
    // Like prune(): a full marker table must not cause a complete scan on every new-network success.
    if (knownPruned && elapsed(now, lastKnownPrune) < TimeUnit.SECONDS.toNanos(1))
      return;
    lastKnownPrune = now;
    knownPruned = true;
    markersByIdentity.entrySet().removeIf(byIdentity -> {
      byIdentity.getValue().keySet().removeIf(pair -> {
        boolean stale = elapsed(now, known.get(pair)) >= knownTtlNanos;
        if (stale)
          known.remove(pair);
        return stale;
      });
      return byIdentity.getValue().isEmpty();
    });
  }

  private boolean expired(Entry entry, long now) {
    if (entry.active > 0)
      return false;
    return entry.cooling
      ? elapsed(now, entry.blockedAt) >= cooldownNanos
      : entry.failures == 0 || elapsed(now, entry.windowStarted) >= windowNanos;
  }

  private void prune(long now) {
    // A full table must not cause a complete scan on every rejected identifier.
    if (pruned && elapsed(now, lastPrune) < TimeUnit.SECONDS.toNanos(1))
      return;
    lastPrune = now;
    pruned = true;
    pairs.values().removeIf(entry -> expired(entry, now));
    identities.values().removeIf(entry -> expired(entry, now));
  }

  /** IPv6 clients are grouped by /64 so one host cannot rotate through its own prefix. */
  static String bucket(String resolvedClient) {
    if (resolvedClient == null || resolvedClient.isBlank() || UNKNOWN_CLIENT.equals(resolvedClient))
      return UNKNOWN_CLIENT;
    if (resolvedClient.indexOf(':') < 0)
      return resolvedClient;
    // The JDK parses a literal only when the first character is a hex digit or ':'; anything else would be resolved
    // by name. Requiring that first character and hex/':'/'.' afterwards keeps getByName literal-only. 45 characters
    // is the longest IPv6 text form.
    if (resolvedClient.length() > 45 || !resolvedClient.matches("[0-9A-Fa-f:][0-9A-Fa-f:.]*"))
      return UNKNOWN_CLIENT;
    try {
      InetAddress address = InetAddress.getByName(resolvedClient);
      if (!(address instanceof Inet6Address))
        return address.getHostAddress();
      byte[] bytes = address.getAddress();
      Arrays.fill(bytes, 8, 16, (byte) 0);
      return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
    } catch (UnknownHostException | SecurityException invalid) {
      return UNKNOWN_CLIENT;
    }
  }

  private String key(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    byte[] digest = null;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(identityKey);
      digest = mac.doFinal(bytes);
      return HexFormat.of().formatHex(digest);
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("Login admission unavailable");
    } finally {
      Arrays.fill(bytes, (byte) 0);
      if (digest != null)
        Arrays.fill(digest, (byte) 0);
    }
  }

  private static void bounded(int value, int minimum, int maximum) {
    if (value < minimum || value > maximum)
      throw new IllegalArgumentException("Login throttle settings are out of bounds");
  }

  private static long elapsed(long now, long started) {
    return Math.max(0, now - started);
  }

  private static long seconds(long nanos) {
    return Math.max(1, (nanos + 999_999_999L) / 1_000_000_000L);
  }

  private static ResponseStatusException limited(long retrySeconds) {
    return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
      "Sign-in is temporarily unavailable. Try again later.") {
      @Override
      public HttpHeaders getHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, Long.toString(retrySeconds));
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        return headers;
      }
    };
  }

  public final class Attempt implements AutoCloseable {
    private final String identity;
    private final String pair;
    private final String bucket;
    private final Entry pairEntry;
    private final Entry identityEntry;
    private final boolean wasKnown;
    private boolean completed;

    private Attempt(String identity, String pair, String bucket, Entry pairEntry, Entry identityEntry,
      boolean wasKnown) {
      this.identity = identity;
      this.pair = pair;
      this.bucket = bucket;
      this.pairEntry = pairEntry;
      this.identityEntry = identityEntry;
      this.wasKnown = wasKnown;
    }

    public void failed() {
      complete(Boolean.FALSE);
    }

    public void succeeded() {
      complete(Boolean.TRUE);
    }

    @Override
    public void close() {
      complete(null);
    }

    private void complete(Boolean valid) {
      synchronized (LoginAttemptLimiter.this) {
        if (completed)
          return;
        completed = true;
        long now = clock.getAsLong();
        pairEntry.active--;
        identityEntry.active--;
        if (!wasKnown)
          identityEntry.activeUnknown--;
        if (Boolean.TRUE.equals(valid)) {
          // Success clears only this pair; the identity-wide count is kept so an owner's sign-in cannot reset an
          // attacker's budget.
          pairEntry.failures = 0;
          pairEntry.cooling = false;
          remember(identity, pair, bucket, now);
        } else if (Boolean.FALSE.equals(valid)) {
          recordFailure(pairEntry, now);
          recordFailure(identityEntry, now);
        }
        removeIfIdle(pairs, pair, pairEntry);
        removeIfIdle(identities, identity, identityEntry);
      }
    }

    private void recordFailure(Entry entry, long now) {
      endElapsedCooldown(entry, now);
      if (entry.cooling)
        return;
      if (entry.failures == 0 || elapsed(now, entry.windowStarted) >= windowNanos) {
        entry.failures = 0;
        entry.windowStarted = now;
      }
      if (++entry.failures >= failureLimit) {
        entry.cooling = true;
        entry.blockedAt = now;
      }
    }

    private void removeIfIdle(Map<String, Entry> table, String key, Entry entry) {
      if (table.get(key) == entry && entry.active == 0 && entry.failures == 0 && !entry.cooling)
        table.remove(key);
    }
  }

  private static final class Entry {
    private int failures;
    private long windowStarted;
    private long blockedAt;
    private int active;
    private int activeUnknown;
    private boolean cooling;
  }
}
