package dev.keynest.manager.auth;

import dev.keynest.manager.config.LoginThrottleProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.limits.LoginBudgets;
import dev.keynest.manager.limits.LoginBudgets.Admission;
import dev.keynest.manager.limits.LoginBudgets.Admitted;
import dev.keynest.manager.limits.LoginBudgets.Counted;
import dev.keynest.manager.limits.LoginBudgets.Refused;
import dev.keynest.manager.limits.LoginBudgets.Verdict;
import dev.keynest.manager.security.ClientBucket;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Sign-in admission (#298, #395, ADR-0027 §3). Failures count per (identity, client bucket) and per identity across all
 * clients, in budgets that every API instance shares through the database ({@link LoginBudgets}). The identity-wide
 * cooldown refuses only clients that are not known for that identity; a client becomes known after a successful
 * sign-in from the same bucket. Identities and pairs are stored as keyed digests under the limits key.
 *
 * <p>The limit of one attempt in flight per pair and {@value #MAX_IN_FLIGHT_PER_IDENTITY} per identity (one of them from
 * an unknown client) stays per process. A database that cannot be reached refuses the sign-in with 503; it never lets
 * an attempt through uncounted. See docs/design/login-availability/DESIGN.md.
 */
@Component
public final class LoginAttemptLimiter {
  /** Bucket used when the caller has no resolved client; never becomes known. */
  public static final String UNKNOWN_CLIENT = ClientBucket.UNKNOWN;
  static final int MAX_MARKERS_PER_IDENTITY = LoginBudgets.MAX_MARKERS_PER_IDENTITY;
  static final String PAIR_PURPOSE = "login-pair";
  static final String IDENTITY_PURPOSE = "login-identity";
  static final String SESSION_PASSWORD_PAIR_PURPOSE = "session-password";
  static final String SESSION_PASSWORD_IDENTITY_PURPOSE = "session-password-all";
  private static final int MAX_IN_FLIGHT_PER_IDENTITY = 2;
  private static final String REASON = "Sign-in is temporarily unavailable. Try again later.";
  private static final Logger LOG = LoggerFactory.getLogger(LoginAttemptLimiter.class);

  private final Map<String, InFlight> pairs = new HashMap<>();
  private final Map<String, InFlight> identities = new HashMap<>();
  private final LoginBudgets budgets;
  private final LimitsKey limitsKey;

  @Autowired
  public LoginAttemptLimiter(LoginThrottleProperties properties, LoginBudgets budgets, LimitsKey limitsKey) {
    bounded(properties.getFailureLimit(), 1, 100);
    bounded(properties.getWindowSeconds(), 1, 3600);
    bounded(properties.getCooldownSeconds(), 1, 3600);
    bounded(properties.getMaxEntries(), 1, 100_000);
    bounded(properties.getKnownClientTtlSeconds(), 0, 7_776_000);
    bounded(properties.getMaxKnownClients(), 1, 100_000);
    this.budgets = Objects.requireNonNull(budgets, "budgets");
    this.limitsKey = Objects.requireNonNull(limitsKey, "limitsKey");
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
    byte[] identity;
    byte[] pair;
    boolean known;
    try {
      identity = limitsKey.digest(IDENTITY_PURPOSE, normalizedIdentifier);
      pair = limitsKey.digest(PAIR_PURPOSE, normalizedIdentifier + '\0' + bucket);
      known = !UNKNOWN_CLIENT.equals(bucket) && budgets.known(pair);
    } catch (RuntimeException unavailable) {
      throw unavailable();
    }
    String identityHex = HexFormat.of().formatHex(identity);
    String pairHex = HexFormat.of().formatHex(pair);
    reserve(identityHex, pairHex, known);
    Runnable release = () -> release(identityHex, pairHex, known);
    return admitted(identity, pair, bucket, known, release);
  }

  /**
   * ADR-0033 §2: admission for an account password that a signed-in session gives again, with the same limits as
   * sign-in but a budget of its own per session. Failed sign-ins from outside never use it up, it never slows down
   * signing in, and guessing from one session never keeps the owner's other sessions from their password steps, such as
   * signing out all devices. Checks at the same moment are allowed: those without a verdict count toward the limit.
   */
  public Attempt beginSessionPassword(String sessionDigest) {
    if (sessionDigest == null || !sessionDigest.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Invalid session digest");
    byte[] identity;
    byte[] pair;
    try {
      identity = limitsKey.digest(SESSION_PASSWORD_IDENTITY_PURPOSE, sessionDigest);
      pair = limitsKey.digest(SESSION_PASSWORD_PAIR_PURPOSE, sessionDigest);
    } catch (RuntimeException unavailable) {
      throw unavailable();
    }
    // Only a live session gets here, so it is admitted like a known client: also when outsiders fill the tables.
    return admitted(identity, pair, UNKNOWN_CLIENT, true, () -> {
    });
  }

  private Attempt admitted(byte[] identity, byte[] pair, String bucket, boolean known, Runnable release) {
    Admission admission;
    try {
      admission = budgets.admit(pair, identity, known);
    } catch (RuntimeException unavailable) {
      release.run();
      throw unavailable();
    }
    if (admission instanceof Admitted admitted)
      return new Attempt(identity, pair, bucket, release, admitted.counted());
    release.run();
    throw limited(admission instanceof Refused refused ? refused.retrySeconds() : 1);
  }

  private synchronized void reserve(String identity, String pair, boolean known) {
    InFlight pairEntry = pairs.get(pair);
    InFlight identityEntry = identities.get(identity);
    if (pairEntry != null && pairEntry.active > 0)
      throw limited(1);
    if (identityEntry != null
      && (identityEntry.active >= MAX_IN_FLIGHT_PER_IDENTITY || !known && identityEntry.activeUnknown >= 1))
      throw limited(1);
    pairs.computeIfAbsent(pair, ignored -> new InFlight()).active++;
    InFlight held = identities.computeIfAbsent(identity, ignored -> new InFlight());
    held.active++;
    if (!known)
      held.activeUnknown++;
  }

  private synchronized void release(String identity, String pair, boolean known) {
    InFlight pairEntry = pairs.get(pair);
    if (pairEntry != null && --pairEntry.active <= 0)
      pairs.remove(pair);
    InFlight identityEntry = identities.get(identity);
    if (identityEntry != null) {
      identityEntry.active--;
      if (!known)
        identityEntry.activeUnknown--;
      if (identityEntry.active <= 0)
        identities.remove(identity);
    }
  }

  /** IPv6 clients are grouped by /64 so one host cannot rotate through its own prefix. */
  static String bucket(String resolvedClient) {
    return ClientBucket.of(resolvedClient);
  }

  private static void bounded(int value, int minimum, int maximum) {
    if (value < minimum || value > maximum)
      throw new IllegalArgumentException("Login throttle settings are out of bounds");
  }

  private static ResponseStatusException limited(long retrySeconds) {
    return refusal(HttpStatus.TOO_MANY_REQUESTS, retrySeconds);
  }

  private static ResponseStatusException unavailable() {
    return refusal(HttpStatus.SERVICE_UNAVAILABLE, 1);
  }

  private static ResponseStatusException refusal(HttpStatus status, long retrySeconds) {
    return new ResponseStatusException(status, REASON) {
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
    private final byte[] identity;
    private final byte[] pair;
    private final String bucket;
    private final Runnable release;
    private final List<Counted> counted;
    private boolean completed;

    private Attempt(byte[] identity, byte[] pair, String bucket, Runnable release, List<Counted> counted) {
      this.identity = identity;
      this.pair = pair;
      this.bucket = bucket;
      this.release = release;
      this.counted = counted;
    }

    public void failed() {
      complete(Verdict.FAILED);
    }

    public void succeeded() {
      complete(Verdict.SUCCEEDED);
    }

    @Override
    public void close() {
      complete(Verdict.ABORTED);
    }

    private void complete(Verdict verdict) {
      synchronized (this) {
        if (completed)
          return;
        completed = true;
      }
      try {
        budgets.complete(pair, identity, counted, verdict);
      } catch (RuntimeException unavailable) {
        // The attempt stays held until its window ends; the caller's sign-in outcome is not changed.
        LOG.warn("Sign-in budget update unavailable; the attempt stays held until its window ends.");
        release.run();
        return;
      }
      try {
        if (verdict == Verdict.SUCCEEDED && !UNKNOWN_CLIENT.equals(bucket))
          budgets.remember(identity, pair);
      } catch (RuntimeException unavailable) {
        LOG.warn("Known-client marker update unavailable; this network is not remembered for this sign-in.");
      } finally {
        release.run();
      }
    }
  }

  private static final class InFlight {
    private int active;
    private int activeUnknown;
  }
}
