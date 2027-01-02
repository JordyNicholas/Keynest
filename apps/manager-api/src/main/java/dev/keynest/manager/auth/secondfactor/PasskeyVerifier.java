package dev.keynest.manager.auth.secondfactor;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.AttestedCredentialDataConverter;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticatorTransport;
import com.webauthn4j.data.PublicKeyCredentialParameters;
import com.webauthn4j.data.PublicKeyCredentialType;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.attestation.authenticator.AAGUID;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.ClientDataType;
import com.webauthn4j.data.client.CollectedClientData;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import com.webauthn4j.verifier.exception.MaliciousCounterValueException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The WebAuthn checks of ADR-0034 §4, on webauthn4j-core: parsing and verifying registration and sign-in responses
 * (client data type, challenge, exact origin, RP ID hash, flags, COSE key and signature), plus the rules Keynest adds:
 * attestation {@code none} and never trusted, ES256/EdDSA/RS256 only, user presence required, user verification
 * preferred, no {@code crossOrigin} or {@code topOrigin}, credential IDs up to 1,023 bytes, a backup-eligible flag fixed
 * at registration, and the signature counter rule (both zero, or strictly greater). Nothing here touches the database.
 */
@Component
final class PasskeyVerifier {
  static final long TIMEOUT_MILLIS = 5 * 60 * 1000;
  static final int MAX_CREDENTIAL_ID = 1023;
  static final List<COSEAlgorithmIdentifier> ALGORITHMS = List.of(COSEAlgorithmIdentifier.ES256,
    COSEAlgorithmIdentifier.EdDSA, COSEAlgorithmIdentifier.RS256);
  private static final Set<String> TRANSPORTS = Set.of("usb", "nfc", "ble", "smart-card", "hybrid", "internal");
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

  /** Why a response was refused. Only {@link #COUNTER} is recorded as its own event; none is shown to the client. */
  enum Reason {
    MALFORMED, INVALID, COUNTER
  }

  /** A refused response; carries no response content, credential ID or library message. */
  static final class Refused extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Reason reason;

    Refused(Reason reason) {
      super(reason.name(), null, false, false);
      this.reason = reason;
    }

    Reason reason() {
      return reason;
    }
  }

  /** A parsed registration response: the challenge it names, read before the ceremony is found. */
  record Registration(RegistrationData data, byte[] challenge) {
    @Override
    public String toString() {
      return "PasskeyRegistration[redacted]";
    }
  }

  /** A parsed sign-in response: the challenge and the credential it names, read before anything is looked up. */
  record Assertion(AuthenticationData data, byte[] challenge, byte[] credentialId) {
    @Override
    public String toString() {
      return "PasskeyAssertion[redacted]";
    }
  }

  /** What a verified registration stores. */
  record NewPasskey(byte[] credentialId, byte[] publicKey, int algorithm, long signCount, String transports,
    byte[] aaguid, boolean backupEligible, boolean backedUp, boolean uvInitialized) {
    @Override
    public String toString() {
      return "NewPasskey[redacted]";
    }
  }

  /** What a verified sign-in updates. */
  record Use(long signCount, boolean backedUp, boolean userVerified) {
  }

  private final ObjectConverter converter = new ObjectConverter();
  private final WebAuthnManager manager = WebAuthnManager.createNonStrictWebAuthnManager(converter);
  private final AttestedCredentialDataConverter credentials = new AttestedCredentialDataConverter(converter);

  // ---- options -----------------------------------------------------------------------------------------------------

  /** {@code PublicKeyCredentialCreationOptionsJSON} for {@code navigator.credentials.create}. */
  Map<String, Object> creationOptions(PasskeySettings settings, byte[] challenge, byte[] userHandle, String email,
    List<PasskeyStore.Passkey> existing) {
    Map<String, Object> options = new LinkedHashMap<>();
    options.put("challenge", B64.encodeToString(challenge));
    options.put("rp", Map.of("id", settings.rpId(), "name", "Keynest"));
    options.put("user", Map.of("id", B64.encodeToString(userHandle), "name", email, "displayName", email));
    List<Map<String, Object>> parameters = new ArrayList<>();
    for (COSEAlgorithmIdentifier algorithm : ALGORITHMS)
      parameters.add(Map.of("type", "public-key", "alg", algorithm.getValue()));
    options.put("pubKeyCredParams", parameters);
    options.put("timeout", TIMEOUT_MILLIS);
    options.put("excludeCredentials", descriptors(existing));
    options.put("authenticatorSelection",
      Map.of("residentKey", "preferred", "requireResidentKey", false, "userVerification", "preferred"));
    options.put("attestation", "none");
    options.put("hints", List.of());
    options.put("extensions", Map.of());
    return options;
  }

  /** {@code PublicKeyCredentialRequestOptionsJSON} for {@code navigator.credentials.get}. */
  Map<String, Object> requestOptions(PasskeySettings settings, byte[] challenge, List<PasskeyStore.Passkey> allowed,
    boolean personRequired) {
    Map<String, Object> options = new LinkedHashMap<>();
    options.put("challenge", B64.encodeToString(challenge));
    options.put("timeout", TIMEOUT_MILLIS);
    options.put("rpId", settings.rpId());
    options.put("allowCredentials", descriptors(allowed));
    options.put("userVerification", personRequired ? "required" : "preferred");
    options.put("hints", List.of());
    options.put("extensions", Map.of());
    return options;
  }

  private static List<Map<String, Object>> descriptors(List<PasskeyStore.Passkey> passkeys) {
    List<Map<String, Object>> list = new ArrayList<>();
    for (PasskeyStore.Passkey passkey : passkeys) {
      Map<String, Object> descriptor = new LinkedHashMap<>();
      descriptor.put("type", "public-key");
      descriptor.put("id", B64.encodeToString(passkey.credentialId()));
      if (passkey.transports() != null && !passkey.transports().isEmpty())
        descriptor.put("transports", List.of(passkey.transports().split(",")));
      list.add(descriptor);
    }
    return list;
  }

  // ---- registration ------------------------------------------------------------------------------------------------

  Registration parseRegistration(String json) {
    try {
      RegistrationData data = manager.parseRegistrationResponseJSON(Objects.requireNonNull(json));
      CollectedClientData client = data.getCollectedClientData();
      var challenge = client == null ? null : client.getChallenge();
      if (challenge == null || data.getAttestationObject() == null)
        throw new Refused(Reason.MALFORMED);
      return new Registration(data, challenge.getValue());
    } catch (Refused refused) {
      throw refused;
    } catch (RuntimeException malformed) {
      throw new Refused(Reason.MALFORMED);
    }
  }

  NewPasskey verifyRegistration(PasskeySettings settings, Registration registration) {
    RegistrationData data = registration.data();
    try {
      checkClientData(data.getCollectedClientData(), ClientDataType.WEBAUTHN_CREATE);
      List<PublicKeyCredentialParameters> parameters = ALGORITHMS.stream()
        .map(algorithm -> new PublicKeyCredentialParameters(PublicKeyCredentialType.PUBLIC_KEY, algorithm)).toList();
      manager.verify(data,
        new RegistrationParameters(server(settings, registration.challenge()), parameters, false, true));
      var attestation = data.getAttestationObject();
      AuthenticatorData<?> authenticator = attestation == null ? null : attestation.getAuthenticatorData();
      AttestedCredentialData attested = authenticator == null ? null : authenticator.getAttestedCredentialData();
      var coseKey = attested == null ? null : attested.getCOSEKey();
      var coseAlgorithm = coseKey == null ? null : coseKey.getAlgorithm();
      if (authenticator == null || attested == null || coseAlgorithm == null || !authenticator.isFlagUP())
        throw new Refused(Reason.INVALID);
      byte[] credentialId = attested.getCredentialId();
      if (credentialId == null || credentialId.length == 0 || credentialId.length > MAX_CREDENTIAL_ID)
        throw new Refused(Reason.INVALID);
      long algorithm = coseAlgorithm.getValue();
      if (ALGORITHMS.stream().noneMatch(allowed -> allowed.getValue() == algorithm))
        throw new Refused(Reason.INVALID);
      // A backed-up passkey must be backup-eligible (WebAuthn §6.1).
      if (authenticator.isFlagBS() && !authenticator.isFlagBE())
        throw new Refused(Reason.INVALID);
      byte[] encoded = credentials.convert(attested);
      byte[] publicKey = Arrays.copyOfRange(encoded, 18 + credentialId.length, encoded.length);
      AAGUID aaguid = attested.getAaguid();
      return new NewPasskey(credentialId.clone(), publicKey, (int) algorithm, authenticator.getSignCount(),
        transports(data.getTransports()), aaguid.getBytes(), authenticator.isFlagBE(), authenticator.isFlagBS(),
        authenticator.isFlagUV());
    } catch (Refused refused) {
      throw refused;
    } catch (RuntimeException invalid) {
      throw new Refused(Reason.INVALID);
    }
  }

  private static String transports(Set<AuthenticatorTransport> transports) {
    if (transports == null)
      return null;
    String joined = transports.stream().filter(Objects::nonNull).map(AuthenticatorTransport::getValue)
      .filter(TRANSPORTS::contains).collect(Collectors.toCollection(TreeSet::new)).stream()
      .collect(Collectors.joining(","));
    return joined.isEmpty() ? null : joined;
  }

  // ---- sign-in -----------------------------------------------------------------------------------------------------

  Assertion parseAssertion(String json) {
    try {
      AuthenticationData data = manager.parseAuthenticationResponseJSON(Objects.requireNonNull(json));
      CollectedClientData client = data.getCollectedClientData();
      var challenge = client == null ? null : client.getChallenge();
      byte[] credentialId = data.getCredentialId();
      if (challenge == null || credentialId == null || data.getAuthenticatorData() == null || credentialId.length == 0
        || credentialId.length > MAX_CREDENTIAL_ID)
        throw new Refused(Reason.MALFORMED);
      return new Assertion(data, challenge.getValue(), credentialId.clone());
    } catch (Refused refused) {
      throw refused;
    } catch (RuntimeException malformed) {
      throw new Refused(Reason.MALFORMED);
    }
  }

  /**
   * Verifies a sign-in response against the stored passkey and the account's user handle. The caller has already
   * matched the challenge to a live ceremony of this owner and step, and found the passkey among the owner's own.
   */
  Use verifyAssertion(PasskeySettings settings, Assertion assertion, PasskeyStore.Passkey passkey, byte[] userHandle) {
    AuthenticationData data = assertion.data();
    try {
      checkClientData(data.getCollectedClientData(), ClientDataType.WEBAUTHN_GET);
      // A handle returned at sign-in must be the account's own.
      byte[] presentedHandle = data.getUserHandle();
      if (presentedHandle != null && !java.security.MessageDigest.isEqual(presentedHandle, userHandle))
        throw new Refused(Reason.INVALID);
      AuthenticatorData<?> authenticator = data.getAuthenticatorData();
      if (authenticator == null || !authenticator.isFlagUP())
        throw new Refused(Reason.INVALID);
      // The backup-eligible flag was fixed at registration; a passkey whose eligibility changes is refused.
      if (authenticator.isFlagBE() != passkey.backupEligible() || authenticator.isFlagBS() && !authenticator.isFlagBE())
        throw new Refused(Reason.INVALID);
      long presented = authenticator.getSignCount();
      var record = new CredentialRecordImpl(new NoneAttestationStatement(), passkey.uvInitialized(),
        passkey.backupEligible(), passkey.backedUp(), passkey.signCount(), attested(passkey), null, null, null, null);
      manager.verify(data, new AuthenticationParameters(server(settings, assertion.challenge()), record,
        List.of(passkey.credentialId()), false, true));
      // ADR-0034 §4: both counters zero (a synced passkey), or the new one strictly greater (a cloned key is caught).
      // Checked only after the signature, so a forged response never records a cloned-key event. The library applies
      // the same rule and raises MaliciousCounterValueException, mapped below; this is the same check made explicit.
      if ((presented != 0 || passkey.signCount() != 0) && presented <= passkey.signCount())
        throw new Refused(Reason.COUNTER);
      return new Use(presented, authenticator.isFlagBS(), authenticator.isFlagUV());
    } catch (Refused refused) {
      throw refused;
    } catch (MaliciousCounterValueException counter) {
      throw new Refused(Reason.COUNTER);
    } catch (RuntimeException invalid) {
      throw new Refused(Reason.INVALID);
    }
  }

  private AttestedCredentialData attested(PasskeyStore.Passkey passkey) {
    byte[] id = passkey.credentialId();
    ByteBuffer encoded = ByteBuffer.allocate(18 + id.length + passkey.publicKey().length);
    encoded.put(passkey.aaguid() == null ? new byte[16] : passkey.aaguid());
    encoded.putShort((short) id.length);
    encoded.put(id);
    encoded.put(passkey.publicKey());
    return credentials.convert(encoded.array());
  }

  // ---- shared ------------------------------------------------------------------------------------------------------

  /** No sign-in or registration from inside another site's frame. Type, challenge and origin are the library's. */
  private static void checkClientData(CollectedClientData client, ClientDataType type) {
    if (client == null || client.getType() != type || Boolean.TRUE.equals(client.getCrossOrigin())
      || client.getTopOrigin() != null)
      throw new Refused(Reason.INVALID);
  }

  private static ServerProperty server(PasskeySettings settings, byte[] challenge) {
    return ServerProperty.builder().origin(new Origin(settings.origin())).rpId(settings.rpId())
      .challenge(new DefaultChallenge(challenge)).build();
  }
}
