package dev.keynest.manager.auth.secondfactor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A software authenticator for tests (ADR-0034 §11): one ES256 passkey, with every field a test may need to bend
 * (origin, RP ID, client data type, {@code crossOrigin}, {@code topOrigin}, flags, counter, user handle). It writes the
 * JSON of {@code PublicKeyCredential.toJSON()}, as the browser sends it, from the options the API returned.
 */
public final class TestAuthenticator {
  public static final int UP = 0x01, UV = 0x04, BE = 0x08, BS = 0x10, AT = 0x40;
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder B64D = Base64.getUrlDecoder();

  private final KeyPair keys;
  private final byte[] credentialId;
  /** Fields a test may change between ceremonies. */
  public String origin;
  public String rpId;
  public int flags = UP | UV;
  public long counter;
  public Boolean crossOrigin = Boolean.FALSE;
  public String topOrigin;
  public String createType = "webauthn.create";
  public String getType = "webauthn.get";
  /** The user handle sent back at sign-in; {@code null} sends none. Set from the creation options. */
  public byte[] userHandle;
  /** Replaces the challenge the client data names; {@code null} uses the one in the options. */
  public byte[] challengeOverride;

  public TestAuthenticator(String origin, String rpId) {
    this(origin, rpId, 16);
  }

  public TestAuthenticator(String origin, String rpId, int credentialIdLength) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(new ECGenParameterSpec("secp256r1"));
      keys = generator.generateKeyPair();
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
    credentialId = new byte[credentialIdLength];
    new SecureRandom().nextBytes(credentialId);
    this.origin = origin;
    this.rpId = rpId;
  }

  public byte[] credentialId() {
    return credentialId.clone();
  }

  /** The registration response for creation options, as {@code JSON.stringify(credential.toJSON())}. */
  public String register(JsonNode options) {
    userHandle = B64D.decode(options.path("user").path("id").asText());
    byte[] clientData = clientData(createType, challenge(options));
    byte[] authData = registrationAuthData();
    byte[] attestation = cbor(map("fmt", "none", "attStmt", new LinkedHashMap<>(), "authData", authData));
    ObjectNode response = JSON.createObjectNode().put("clientDataJSON", B64.encodeToString(clientData))
      .put("attestationObject", B64.encodeToString(attestation));
    response.putArray("transports").add("internal");
    return credential(response).toString();
  }

  /** The sign-in response for request options; the counter moves forward first unless it stays at zero. */
  public String sign(JsonNode options) {
    if (counter > 0)
      counter++;
    return signAt(options, counter);
  }

  /** The sign-in response with exactly this counter. */
  public String signAt(JsonNode options, long signCount) {
    byte[] clientData = clientData(getType, challenge(options));
    byte[] authData = ByteBuffer.allocate(37).put(sha256(rpId.getBytes(StandardCharsets.UTF_8))).put((byte) flags)
      .putInt((int) signCount).array();
    byte[] signature;
    try {
      Signature signer = Signature.getInstance("SHA256withECDSA");
      signer.initSign(keys.getPrivate());
      signer.update(authData);
      signer.update(sha256(clientData));
      signature = signer.sign();
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
    ObjectNode response = JSON.createObjectNode().put("clientDataJSON", B64.encodeToString(clientData))
      .put("authenticatorData", B64.encodeToString(authData)).put("signature", B64.encodeToString(signature));
    if (userHandle != null)
      response.put("userHandle", B64.encodeToString(userHandle));
    return credential(response).toString();
  }

  private ObjectNode credential(ObjectNode response) {
    ObjectNode credential = JSON.createObjectNode().put("id", B64.encodeToString(credentialId))
      .put("rawId", B64.encodeToString(credentialId)).put("type", "public-key");
    credential.set("response", response);
    credential.putObject("clientExtensionResults");
    credential.put("authenticatorAttachment", "platform");
    return credential;
  }

  private byte[] challenge(JsonNode options) {
    return challengeOverride != null ? challengeOverride : B64D.decode(options.path("challenge").asText());
  }

  private byte[] clientData(String type, byte[] challenge) {
    ObjectNode client = JSON.createObjectNode().put("type", type).put("challenge", B64.encodeToString(challenge))
      .put("origin", origin);
    if (crossOrigin != null)
      client.put("crossOrigin", crossOrigin);
    if (topOrigin != null)
      client.put("topOrigin", topOrigin);
    return client.toString().getBytes(StandardCharsets.UTF_8);
  }

  private byte[] registrationAuthData() {
    ECPublicKey key = (ECPublicKey) keys.getPublic();
    Map<Object, Object> cose = new LinkedHashMap<>();
    cose.put(1, 2);
    cose.put(3, -7);
    cose.put(-1, 1);
    cose.put(-2, unsigned(key.getW().getAffineX()));
    cose.put(-3, unsigned(key.getW().getAffineY()));
    byte[] coseKey = cbor(cose);
    ByteBuffer data = ByteBuffer.allocate(37 + 16 + 2 + credentialId.length + coseKey.length);
    data.put(sha256(rpId.getBytes(StandardCharsets.UTF_8))).put((byte) (flags | AT)).putInt((int) counter);
    data.put(new byte[16]).putShort((short) credentialId.length).put(credentialId).put(coseKey);
    return data.array();
  }

  private static byte[] unsigned(BigInteger value) {
    byte[] raw = value.toByteArray();
    byte[] fixed = new byte[32];
    int copy = Math.min(raw.length, 32);
    System.arraycopy(raw, raw.length - copy, fixed, 32 - copy, copy);
    return fixed;
  }

  private static Map<Object, Object> map(Object... pairs) {
    Map<Object, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2)
      map.put(pairs[i], pairs[i + 1]);
    return map;
  }

  /** The small CBOR subset WebAuthn needs: maps, integers, byte strings and text strings. */
  static byte[] cbor(Object value) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    write(out, value);
    return out.toByteArray();
  }

  private static void write(ByteArrayOutputStream out, Object value) {
    if (value instanceof Integer number) {
      if (number >= 0)
        head(out, 0, number);
      else
        head(out, 1, -1L - number);
    } else if (value instanceof byte[] bytes) {
      head(out, 2, bytes.length);
      out.writeBytes(bytes);
    } else if (value instanceof String text) {
      byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
      head(out, 3, bytes.length);
      out.writeBytes(bytes);
    } else if (value instanceof Map<?, ?> map) {
      head(out, 5, map.size());
      map.forEach((key, item) -> {
        write(out, key);
        write(out, item);
      });
    } else
      throw new IllegalArgumentException("Unsupported CBOR value");
  }

  private static void head(ByteArrayOutputStream out, int major, long length) {
    int type = major << 5;
    if (length < 24)
      out.write(type | (int) length);
    else if (length < 256) {
      out.write(type | 24);
      out.write((int) length);
    } else if (length < 65536) {
      out.write(type | 25);
      out.write((int) (length >> 8));
      out.write((int) length);
    } else {
      out.write(type | 26);
      out.writeBytes(ByteBuffer.allocate(4).putInt((int) length).array());
    }
  }

  static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }
}
