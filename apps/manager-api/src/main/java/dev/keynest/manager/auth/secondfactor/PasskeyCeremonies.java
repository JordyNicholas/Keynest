package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.security.SecurityEventLogger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * WebAuthn challenges and their use (ADR-0034 §4 to §6), inside a caller's transaction that already holds the owner
 * lock. A challenge is 32 random bytes, of which only the SHA-256 digest is stored, with the step it is for, what it is
 * bound to (the sign-in challenge, or this browser session) and the password hash it was issued against. Every use
 * spends it, right or wrong. A passkey counts only for its own owner, and only while two-step sign-in is on.
 */
@Component
final class PasskeyCeremonies {
  static final int CHALLENGE_BYTES = 32;
  static final int MAX_PASSKEYS = 10;

  private final PasskeyStore store;
  private final PasskeyVerifier verifier;
  private final PasskeySettings settings;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  PasskeyCeremonies(PasskeyStore store, PasskeyVerifier verifier, PasskeySettings settings, SecurityEventLogger events,
    Clock clock) {
    this.store = store;
    this.verifier = verifier;
    this.settings = settings;
    this.events = events;
    this.clock = clock;
  }

  boolean enabled() {
    return settings.enabled();
  }

  /** Whether Passkey required is on and enforced: only while passkeys work on this installation (ADR-0034 §2). */
  boolean required(UUID owner) {
    return settings.enabled() && store.required(owner);
  }

  int count(UUID owner) {
    return store.count(owner);
  }

  /** Whether the owner has a passkey that can be used here. */
  boolean usable(UUID owner) {
    return settings.enabled() && store.count(owner) > 0;
  }

  /**
   * Issues request options for one later step, bound to {@code boundTo}. Earlier challenges of the same step and
   * binding go, so one is live at a time.
   */
  Map<String, Object> issueRequest(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash,
    Instant expiresAt) {
    return issueRequest(owner, purpose, boundTo, passwordHash, expiresAt, null);
  }

  /**
   * As above, for one exact content when {@code content}, its SHA-256 digest, isn't {@code null} (ADR-0047 §4). The
   * device must then also check the person: a fingerprint, a face or a PIN.
   */
  Map<String, Object> issueRequest(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash,
    Instant expiresAt, byte[] content) {
    List<PasskeyStore.Passkey> passkeys = store.list(owner);
    if (passkeys.isEmpty())
      throw new SecondFactorFailure(SecondFactorFailure.Code.PASSKEY_NONE);
    store.deleteCeremonies(owner, purpose, boundTo);
    byte[] challenge = issue(owner, purpose, boundTo, passwordHash, expiresAt, content);
    try {
      return verifier.requestOptions(settings, challenge, passkeys, content != null);
    } finally {
      Arrays.fill(challenge, (byte) 0);
    }
  }

  /** Issues creation options for adding a passkey from this browser session. */
  Map<String, Object> issueCreation(UUID owner, byte[] boundTo, String passwordHash, String email) {
    List<PasskeyStore.Passkey> passkeys = store.list(owner);
    if (passkeys.size() >= MAX_PASSKEYS)
      throw new SecondFactorFailure(SecondFactorFailure.Code.PASSKEY_LIMIT);
    store.deleteCeremonies(owner, PasskeyStore.Purpose.REGISTER, boundTo);
    byte[] handle = userHandle(owner);
    byte[] challenge = issue(owner, PasskeyStore.Purpose.REGISTER, boundTo, passwordHash,
      clock.instant().plusMillis(PasskeyVerifier.TIMEOUT_MILLIS), null);
    try {
      return verifier.creationOptions(settings, challenge, handle, email, passkeys);
    } finally {
      Arrays.fill(challenge, (byte) 0);
    }
  }

  /**
   * Verifies a registration response against a live REGISTER challenge of this owner, session and password, and
   * returns what to store. The challenge is spent whatever the outcome.
   */
  PasskeyVerifier.NewPasskey register(UUID owner, byte[] boundTo, String passwordHash, String json) {
    PasskeyVerifier.Registration registration;
    try {
      registration = verifier.parseRegistration(json);
    } catch (PasskeyVerifier.Refused malformed) {
      throw new SecondFactorFailure(SecondFactorFailure.Code.PASSKEY_INVALID);
    }
    if (!spend(owner, PasskeyStore.Purpose.REGISTER, boundTo, passwordHash, registration.challenge(), null))
      throw SecondFactorFailure.spent(SecondFactorFailure.Code.PASSKEY_INVALID);
    try {
      return verifier.verifyRegistration(settings, registration);
    } catch (PasskeyVerifier.Refused refused) {
      throw SecondFactorFailure.spent(SecondFactorFailure.Code.PASSKEY_INVALID);
    }
  }

  /**
   * Whether {@code json} is a right sign-in response for a live challenge of this owner, step, binding and password,
   * from one of the owner's own passkeys. The challenge is spent whatever the outcome; a right response records the
   * use. A counter that does not move forward is refused and recorded as its own event (a cloned key).
   */
  boolean verify(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash, String json) {
    return check(owner, purpose, boundTo, passwordHash, json, null) != Answer.WRONG;
  }

  /** What an answer for one exact content came to. */
  enum Answer {
    RIGHT, WRONG,
    /** The right passkey, but the device didn't check the person, such as a security key without a PIN. */
    PERSON_NOT_CHECKED
  }

  /**
   * As {@link #verify}, for a challenge made for exactly {@code content} (ADR-0047 §4). Such a challenge works for no
   * other content, and a step that has one never takes a challenge without it.
   */
  Answer verifyFor(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash, String json,
    byte[] content) {
    return check(owner, purpose, boundTo, passwordHash, json, Objects.requireNonNull(content, "content"));
  }

  private Answer check(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash, String json,
    byte[] content) {
    if (!settings.enabled())
      return Answer.WRONG;
    PasskeyVerifier.Assertion assertion;
    try {
      assertion = verifier.parseAssertion(json);
    } catch (PasskeyVerifier.Refused malformed) {
      return Answer.WRONG;
    }
    if (!spend(owner, purpose, boundTo, passwordHash, assertion.challenge(), content))
      return Answer.WRONG;
    Optional<PasskeyStore.Passkey> passkey = store.findByCredential(owner, assertion.credentialId());
    Optional<byte[]> handle = store.userHandle(owner);
    if (passkey.isEmpty() || handle.isEmpty())
      return Answer.WRONG;
    PasskeyVerifier.Use use;
    try {
      use = verifier.verifyAssertion(settings, assertion, passkey.orElseThrow(), handle.orElseThrow());
    } catch (PasskeyVerifier.Refused refused) {
      if (refused.reason() == PasskeyVerifier.Reason.COUNTER)
        events.record(SecurityEventLogger.Action.PASSKEY_COUNTER_REFUSED, 401, owner);
      return Answer.WRONG;
    }
    PasskeyStore.Passkey used = passkey.orElseThrow();
    if (!store.recordUse(owner, used.id(), use.signCount(), use.backedUp(), used.uvInitialized() || use.userVerified(),
      clock.instant()))
      return Answer.WRONG;
    return content == null || use.userVerified() ? Answer.RIGHT : Answer.PERSON_NOT_CHECKED;
  }

  /** Ends every open challenge of a browser session that is being replaced (ADR-0041 §5). */
  void endSession(UUID owner, String sessionDigest) {
    store.deleteCeremonies(owner, sessionBinding(sessionDigest));
  }

  /**
   * Finds, checks and deletes the owner's challenge; true only when it was live and for this step, binding and content.
   */
  private boolean spend(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash, byte[] challenge,
    byte[] content) {
    if (challenge == null || challenge.length != CHALLENGE_BYTES)
      return false;
    byte[] digest = sha256(challenge);
    Optional<PasskeyStore.Ceremony> found = store.lockCeremony(owner, digest);
    if (found.isEmpty())
      return false;
    store.deleteCeremony(digest);
    PasskeyStore.Ceremony ceremony = found.orElseThrow();
    return ceremony.purpose() == purpose && MessageDigest.isEqual(ceremony.boundTo(), boundTo)
      && MessageDigest.isEqual(ceremony.passwordDigest(), passwordDigest(passwordHash))
      && MessageDigest.isEqual(ceremony.contentDigest(), content) && ceremony.expiresAt().isAfter(clock.instant());
  }

  private byte[] issue(UUID owner, PasskeyStore.Purpose purpose, byte[] boundTo, String passwordHash, Instant expiresAt,
    byte[] content) {
    byte[] challenge = new byte[CHALLENGE_BYTES];
    random.nextBytes(challenge);
    store.insertCeremony(sha256(challenge), owner, purpose, boundTo, passwordDigest(passwordHash), expiresAt, content);
    return challenge;
  }

  /** The account's WebAuthn user handle: 32 random bytes made once, never the email. */
  private byte[] userHandle(UUID owner) {
    Optional<byte[]> existing = store.userHandle(owner);
    if (existing.isPresent())
      return existing.orElseThrow();
    byte[] handle = new byte[32];
    random.nextBytes(handle);
    store.insertUserHandle(owner, handle);
    return handle;
  }

  /** What a step-up challenge is bound to: this browser session, by a digest of its stored digest. */
  static byte[] sessionBinding(String sessionDigest) {
    return sha256(("keynest.passkey.session:" + Objects.requireNonNull(sessionDigest, "sessionDigest"))
      .getBytes(StandardCharsets.UTF_8));
  }

  static byte[] passwordDigest(String passwordHash) {
    return sha256(passwordHash.getBytes(StandardCharsets.UTF_8));
  }

  static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }
}
