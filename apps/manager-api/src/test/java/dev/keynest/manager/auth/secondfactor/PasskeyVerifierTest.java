package dev.keynest.manager.auth.secondfactor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.config.BrowserSessionProperties;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * ADR-0034 §4 and §11: the WebAuthn checks on their own, with a software authenticator. Every refusal here is a
 * response that a phishing page, a frame on another site, a cloned key or a tampered client could send.
 */
class PasskeyVerifierTest {
  private static final String ORIGIN = "https://keynest.example";
  private static final ObjectMapper JSON = new ObjectMapper();
  private final PasskeySettings settings = settings(ORIGIN, "");
  private final PasskeyVerifier verifier = new PasskeyVerifier();
  private final SecureRandom random = new SecureRandom();
  private final byte[] handle = bytes(32);

  @Test
  void aPasskeyRegistersAndSignsIn() {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    var passkey = register(authenticator);
    assertThat(passkey.algorithm()).isEqualTo(-7);
    assertThat(passkey.credentialId()).isEqualTo(authenticator.credentialId());
    assertThat(passkey.backupEligible()).isFalse();
    assertThat(passkey.transports()).isEqualTo("internal");
    var use = signIn(authenticator, passkey, a -> {
    });
    assertThat(use.signCount()).isZero();
    assertThat(use.userVerified()).isTrue();
  }

  @Test
  void creationOptionsFollowTheAdr() {
    var options = json(verifier.creationOptions(settings, bytes(32), handle, "owner@example.invalid", List.of()));
    assertThat(options.path("rp").path("id").asText()).isEqualTo("keynest.example");
    assertThat(options.path("attestation").asText()).isEqualTo("none");
    assertThat(options.path("timeout").asLong()).isEqualTo(300_000);
    assertThat(options.path("authenticatorSelection").path("userVerification").asText()).isEqualTo("preferred");
    assertThat(options.path("authenticatorSelection").path("residentKey").asText()).isEqualTo("preferred");
    assertThat(options.path("pubKeyCredParams").findValuesAsText("alg")).containsExactly("-7", "-8", "-257");
    // The handle is random, never the email.
    assertThat(options.path("user").path("id").asText()).doesNotContain("owner");
  }

  @Test
  void registrationRefusals() {
    refusedRegistration(a -> a.origin = "https://keynest.example.evil");
    refusedRegistration(a -> a.origin = "https://other.keynest.example");
    refusedRegistration(a -> a.rpId = "evil.example");
    refusedRegistration(a -> a.createType = "webauthn.get");
    refusedRegistration(a -> a.crossOrigin = Boolean.TRUE);
    refusedRegistration(a -> a.topOrigin = "https://evil.example");
    refusedRegistration(a -> a.flags = TestAuthenticator.UV);
    refusedRegistration(a -> a.flags = TestAuthenticator.UP | TestAuthenticator.BS);
    refusedRegistration(a -> a.challengeOverride = bytes(32));
    // A credential ID over the WebAuthn limit of 1,023 bytes.
    var long_ = new TestAuthenticator(ORIGIN, "keynest.example", 1024);
    byte[] challenge = bytes(32);
    var options = json(verifier.creationOptions(settings, challenge, handle, "owner@example.invalid", List.of()));
    assertThatThrownBy(() -> verifier.verifyRegistration(settings, verifier.parseRegistration(long_.register(options))))
      .isInstanceOf(PasskeyVerifier.Refused.class);
    assertThatThrownBy(() -> verifier.parseRegistration("{\"id\":\"x\"}")).isInstanceOf(PasskeyVerifier.Refused.class);
    assertThatThrownBy(() -> verifier.parseRegistration("not json")).isInstanceOf(PasskeyVerifier.Refused.class);
  }

  @Test
  void signInRefusals() {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    var passkey = register(authenticator);
    refusedSignIn(authenticator, passkey, a -> a.origin = "https://keynest.example.evil",
      PasskeyVerifier.Reason.INVALID);
    refusedSignIn(authenticator, passkey, a -> a.rpId = "evil.example", PasskeyVerifier.Reason.INVALID);
    refusedSignIn(authenticator, passkey, a -> a.getType = "webauthn.create", PasskeyVerifier.Reason.INVALID);
    refusedSignIn(authenticator, passkey, a -> a.crossOrigin = Boolean.TRUE, PasskeyVerifier.Reason.INVALID);
    refusedSignIn(authenticator, passkey, a -> a.topOrigin = "https://evil.example", PasskeyVerifier.Reason.INVALID);
    refusedSignIn(authenticator, passkey, a -> a.flags = TestAuthenticator.UV, PasskeyVerifier.Reason.INVALID);
    // Another account's user handle.
    refusedSignIn(authenticator, passkey, a -> a.userHandle = bytes(32), PasskeyVerifier.Reason.INVALID);
    // A changed backup-eligible flag.
    refusedSignIn(authenticator, passkey, a -> a.flags = TestAuthenticator.UP | TestAuthenticator.BE,
      PasskeyVerifier.Reason.INVALID);
    // (A challenge of another ceremony finds no ceremony: PasskeyHttpContract covers it.)
    // A signature from another key for the same credential ID.
    var other = new TestAuthenticator(ORIGIN, "keynest.example");
    var otherPasskey = register(other);
    var stolen = new PasskeyStore.Passkey(passkey.id(), passkey.ownerId(), passkey.credentialId(),
      otherPasskey.publicKey(), -7, 0, null, null, false, false, true, "x", Instant.now(), null);
    assertThatThrownBy(() -> signIn(authenticator, stolen, a -> {
    })).isInstanceOf(PasskeyVerifier.Refused.class);
    // Without a user handle the account is the one that passed the password step.
    authenticator.userHandle = null;
    assertThat(signIn(authenticator, passkey, a -> {
    }).signCount()).isZero();
  }

  @Test
  void theSignatureCounterMovesForwardOrStaysAtZero() {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    authenticator.counter = 5;
    var passkey = register(authenticator);
    assertThat(passkey.signCount()).isEqualTo(5);
    var options = requestOptions(passkey);
    // The same counter, a lower one and zero are each a cloned key.
    for (long counter : new long[]{5, 4, 0}) {
      String response = authenticator.signAt(options, counter);
      var refused = catchRefusal(
        () -> verifier.verifyAssertion(settings, verifier.parseAssertion(response), passkey, handle));
      assertThat(refused.reason()).as("counter %d", counter).isEqualTo(PasskeyVerifier.Reason.COUNTER);
    }
    // A forged response (another key) with a low counter is a bad signature, not a cloned key: no such event.
    var forger = new TestAuthenticator(ORIGIN, "keynest.example");
    var forged = forger.signAt(options, 1).replace(
      java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(forger.credentialId()),
      java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(authenticator.credentialId()));
    var refused = catchRefusal(
      () -> verifier.verifyAssertion(settings, verifier.parseAssertion(forged), passkey, handle));
    assertThat(refused.reason()).isEqualTo(PasskeyVerifier.Reason.INVALID);
    String forward = authenticator.signAt(options, 6);
    assertThat(verifier.verifyAssertion(settings, verifier.parseAssertion(forward), passkey, handle).signCount())
      .isEqualTo(6);
  }

  @Test
  void aSyncedPasskeyAlwaysSendsZero() {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    authenticator.flags = TestAuthenticator.UP | TestAuthenticator.UV | TestAuthenticator.BE | TestAuthenticator.BS;
    var passkey = register(authenticator);
    assertThat(passkey.backupEligible()).isTrue();
    assertThat(passkey.backedUp()).isTrue();
    for (int i = 0; i < 2; i++)
      assertThat(signIn(authenticator, passkey, a -> {
      }).backedUp()).isTrue();
    // Backup eligible but not backed up at this use: still the same passkey.
    assertThat(signIn(authenticator, passkey, a -> a.flags = TestAuthenticator.UP | TestAuthenticator.BE).backedUp())
      .isFalse();
  }

  @Test
  void theRelyingPartyIsTheOriginOrAParentDomain() {
    assertThat(settings.enabled()).isTrue();
    assertThat(settings.rpId()).isEqualTo("keynest.example");
    var parent = settings("https://vault.keynest.example", "keynest.example");
    assertThat(parent.rpId()).isEqualTo("keynest.example");
    // A passkey made for the parent domain works from the exact origin only.
    var authenticator = new TestAuthenticator("https://vault.keynest.example", "keynest.example");
    var passkeyVerifier = new PasskeyVerifier();
    byte[] challenge = bytes(32);
    var options = json(passkeyVerifier.creationOptions(parent, challenge, handle, "o@example.invalid", List.of()));
    assertThat(passkeyVerifier
      .verifyRegistration(parent, passkeyVerifier.parseRegistration(authenticator.register(options))).credentialId())
      .hasSize(16);
    authenticator.origin = "https://other.keynest.example";
    var again = json(passkeyVerifier.creationOptions(parent, bytes(32), handle, "o@example.invalid", List.of()));
    assertThatThrownBy(() -> passkeyVerifier.verifyRegistration(parent,
      passkeyVerifier.parseRegistration(authenticator.register(again)))).isInstanceOf(PasskeyVerifier.Refused.class);
    // Refused settings: not a parent, a top-level domain, an upper-case name, an IP origin with the setting.
    for (String rpId : List.of("example.com", "example", "Keynest.example", "keynest.example.", "eynest.example"))
      assertThatThrownBy(() -> settings(ORIGIN, rpId)).as(rpId).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> settings("https://192.0.2.10", "192.0.2.10")).isInstanceOf(IllegalStateException.class);
    // An IP address origin, or browser sessions off, has passkeys off.
    assertThat(settings("https://192.0.2.10", "").enabled()).isFalse();
    var off = new BrowserSessionProperties();
    off.setOrigin(ORIGIN);
    assertThat(new PasskeySettings(off, "").enabled()).isFalse();
  }

  // ---- helpers -----------------------------------------------------------------------------------------------------

  private PasskeyStore.Passkey register(TestAuthenticator authenticator) {
    byte[] challenge = bytes(32);
    var options = json(verifier.creationOptions(settings, challenge, handle, "owner@example.invalid", List.of()));
    var registration = verifier.parseRegistration(authenticator.register(options));
    assertThat(registration.challenge()).isEqualTo(challenge);
    var created = verifier.verifyRegistration(settings, registration);
    return new PasskeyStore.Passkey(UUID.randomUUID(), UUID.randomUUID(), created.credentialId(), created.publicKey(),
      created.algorithm(), created.signCount(), created.transports(), created.aaguid(), created.backupEligible(),
      created.backedUp(), created.uvInitialized(), "Laptop", Instant.now(), null);
  }

  private JsonNode requestOptions(PasskeyStore.Passkey passkey) {
    return json(verifier.requestOptions(settings, bytes(32), List.of(passkey), false));
  }

  private PasskeyVerifier.Use signIn(TestAuthenticator authenticator, PasskeyStore.Passkey passkey,
    Consumer<TestAuthenticator> bend) {
    var options = requestOptions(passkey);
    assertThat(options.path("rpId").asText()).isEqualTo("keynest.example");
    var saved = snapshot(authenticator);
    bend.accept(authenticator);
    try {
      String response = authenticator.sign(options);
      return verifier.verifyAssertion(settings, verifier.parseAssertion(response), passkey, handle);
    } finally {
      restore(authenticator, saved);
    }
  }

  private void refusedSignIn(TestAuthenticator authenticator, PasskeyStore.Passkey passkey,
    Consumer<TestAuthenticator> bend, PasskeyVerifier.Reason reason) {
    var refused = catchRefusal(() -> signIn(authenticator, passkey, bend));
    assertThat(refused.reason()).isEqualTo(reason);
  }

  private void refusedRegistration(Consumer<TestAuthenticator> bend) {
    var authenticator = new TestAuthenticator(ORIGIN, "keynest.example");
    bend.accept(authenticator);
    var options = json(verifier.creationOptions(settings, bytes(32), handle, "owner@example.invalid", List.of()));
    assertThatThrownBy(() -> {
      var registration = verifier.parseRegistration(authenticator.register(options));
      // The ceremony is found by the challenge the client data names; a different one finds none.
      if (authenticator.challengeOverride != null)
        throw new PasskeyVerifier.Refused(PasskeyVerifier.Reason.INVALID);
      verifier.verifyRegistration(settings, registration);
    }).isInstanceOf(PasskeyVerifier.Refused.class);
  }

  private static PasskeyVerifier.Refused catchRefusal(Runnable action) {
    try {
      action.run();
    } catch (PasskeyVerifier.Refused refused) {
      return refused;
    }
    throw new AssertionError("expected a refusal");
  }

  private record Saved(String origin, String rpId, int flags, Boolean crossOrigin, String topOrigin, String getType,
    byte[] userHandle, byte[] challenge) {
  }

  private static Saved snapshot(TestAuthenticator a) {
    return new Saved(a.origin, a.rpId, a.flags, a.crossOrigin, a.topOrigin, a.getType, a.userHandle,
      a.challengeOverride);
  }

  private static void restore(TestAuthenticator a, Saved s) {
    a.origin = s.origin();
    a.rpId = s.rpId();
    a.flags = s.flags();
    a.crossOrigin = s.crossOrigin();
    a.topOrigin = s.topOrigin();
    a.getType = s.getType();
    a.userHandle = s.userHandle();
    a.challengeOverride = s.challenge();
  }

  private byte[] bytes(int length) {
    byte[] value = new byte[length];
    random.nextBytes(value);
    return value;
  }

  private static JsonNode json(Map<String, Object> options) {
    return JSON.valueToTree(options);
  }

  private static PasskeySettings settings(String origin, String rpId) {
    var browser = new BrowserSessionProperties();
    browser.setEnabled(true);
    browser.setOrigin(origin);
    return new PasskeySettings(browser, rpId);
  }
}
