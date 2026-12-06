package dev.keynest.seal;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Seal v2 envelope (ADR-0024): a fully authenticated header and a suite registry.
 *
 * <pre>
 * version (1) = 0x02 | suite (2, BE) | flags (1) = 0x00 | keyIdLen (1) 1..255 | keyId | extLen (2, BE) | ext
 *   | nonce (12) | ciphertext | tag (16)
 * </pre>
 *
 * <p>
 * Only suite {@code 0x0001} (AES-256-GCM, empty {@code ext}) is implemented. The parser reads exactly the declared
 * lengths and refuses everything else with a {@link SealFormatException} that echoes no input. Provisional library
 * API until the published shape is decided (D6). Manager does not write or read v2 yet.
 */
public final class SealV2Envelope {
  public static final byte VERSION_V2 = 2;
  public static final int SUITE_AES_256_GCM = 0x0001;
  static final int NONCE_LEN = 12;
  static final int TAG_LEN = 16;
  static final int MAX_KEY_ID_LEN = 255;
  private static final byte[] AAD_LABEL = "keynest-seal/v2".getBytes(StandardCharsets.US_ASCII);

  private final int suite;
  private final byte[] keyId;
  private final byte[] nonce;
  private final byte[] ciphertext;
  private final byte[] tag;

  SealV2Envelope(int suite, byte[] keyId, byte[] nonce, byte[] ciphertext, byte[] tag) {
    this.suite = suite;
    this.keyId = keyId.clone();
    this.nonce = nonce.clone();
    this.ciphertext = ciphertext.clone();
    this.tag = tag.clone();
  }

  public int suite() {
    return suite;
  }

  /** The authenticated key ID, already checked to be 1–255 bytes of strict UTF-8 without NUL. */
  public String keyId() {
    return new String(keyId, StandardCharsets.UTF_8);
  }

  public byte[] nonce() {
    return nonce.clone();
  }

  public byte[] ciphertext() {
    return ciphertext.clone();
  }

  public byte[] tag() {
    return tag.clone();
  }

  /**
   * Header bytes from {@code version} through {@code ext}, exactly as serialized. Rebuilding them from the fields is
   * correct only because a suite {@code 0x0001} header has one canonical form; a suite that allows {@code ext} entries
   * must authenticate the parsed header bytes instead.
   */
  byte[] header() {
    return header(suite, keyId);
  }

  static byte[] header(int suite, byte[] keyId) {
    // flags = 0x00 and empty ext: the only header suite 0x0001 allows.
    return ByteBuffer.allocate(1 + 2 + 1 + 1 + keyId.length + 2).put(VERSION_V2).putShort((short) suite).put((byte) 0)
      .put((byte) keyId.length).put(keyId).putShort((short) 0).array();
  }

  /** {@code "keynest-seal/v2" || header || callerAadLen (4, BE) || callerAad}; null and empty caller AAD are equal. */
  static byte[] aad(byte[] header, byte[] callerAad) {
    byte[] caller = callerAad == null ? new byte[0] : callerAad;
    return ByteBuffer.allocate(AAD_LABEL.length + header.length + 4 + caller.length).put(AAD_LABEL).put(header)
      .putInt(caller.length).put(caller).array();
  }

  public byte[] toBytes() {
    byte[] header = header();
    return ByteBuffer.allocate(header.length + nonce.length + ciphertext.length + tag.length).put(header).put(nonce)
      .put(ciphertext).put(tag).array();
  }

  /** Encodes and checks a caller key ID: 1–255 bytes of UTF-8 without NUL. */
  static byte[] keyIdBytes(String keyId) {
    Objects.requireNonNull(keyId, "keyId");
    byte[] bytes;
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(keyId));
      bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
    } catch (CharacterCodingException e) {
      throw new SealFormatException();
    }
    requireKeyId(bytes);
    return bytes;
  }

  private static void requireKeyId(byte[] keyId) {
    if (keyId.length == 0 || keyId.length > MAX_KEY_ID_LEN)
      throw new SealFormatException();
    for (byte b : keyId)
      if (b == 0)
        throw new SealFormatException();
    try {
      StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(keyId));
    } catch (CharacterCodingException e) {
      throw new SealFormatException();
    }
  }

  /** Strict parse; every refusal is the same {@link SealFormatException}. */
  public static SealV2Envelope fromBytes(byte[] raw) {
    Objects.requireNonNull(raw, "raw");
    var in = ByteBuffer.wrap(raw);
    if (in.remaining() < 5 || in.get() != VERSION_V2)
      throw new SealFormatException();
    int suite = Short.toUnsignedInt(in.getShort());
    int flags = Byte.toUnsignedInt(in.get());
    if (suite != SUITE_AES_256_GCM || flags != 0)
      throw new SealFormatException();
    int keyIdLen = Byte.toUnsignedInt(in.get());
    if (keyIdLen == 0 || in.remaining() < keyIdLen + 2)
      throw new SealFormatException();
    byte[] keyId = new byte[keyIdLen];
    byte[] ext = null;
    byte[] nonce = null;
    byte[] ciphertext = null;
    byte[] tag = null;
    try {
      in.get(keyId);
      requireKeyId(keyId);
      int extLen = Short.toUnsignedInt(in.getShort());
      if (in.remaining() < extLen)
        throw new SealFormatException();
      ext = new byte[extLen];
      in.get(ext);
      requireExt(suite, ext);
      if (in.remaining() < NONCE_LEN + TAG_LEN)
        throw new SealFormatException();
      nonce = new byte[NONCE_LEN];
      in.get(nonce);
      ciphertext = new byte[in.remaining() - TAG_LEN];
      in.get(ciphertext);
      tag = new byte[TAG_LEN];
      in.get(tag);
      // The constructor keeps its own copies.
      return new SealV2Envelope(suite, keyId, nonce, ciphertext, tag);
    } finally {
      SensitiveBuffers.clear(keyId, ext, nonce, ciphertext, tag);
    }
  }

  /**
   * Checks the TLV list ({@code type (1) | length (2, BE) | value}) consumes {@code extLen} exactly and that the suite
   * allows it. Suite {@code 0x0001} allows no entries.
   */
  private static void requireExt(int suite, byte[] ext) {
    var in = ByteBuffer.wrap(ext);
    while (in.hasRemaining()) {
      if (in.remaining() < 3)
        throw new SealFormatException();
      int type = Byte.toUnsignedInt(in.get());
      int length = Short.toUnsignedInt(in.getShort());
      if (type >= 0x80 || in.remaining() < length)
        throw new SealFormatException();
      in.position(in.position() + length);
    }
    if (suite == SUITE_AES_256_GCM && ext.length != 0)
      throw new SealFormatException();
  }
}
