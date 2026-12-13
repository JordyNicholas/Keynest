package dev.keynest.manager.anchor;

import dev.keynest.manager.state.StateDirectory;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The confirmation code of a re-anchor and of the first anchor of an existing installation (ADR-0025 §4).
 *
 * <p>
 * A refused start describes what it found as a {@link MismatchSet}: for every affected user, where their log stands
 * (no log, a verified log's last sequence and MAC, or the SHA-256 of a log the keyring cannot verify), and for every row
 * that differs, its item ID, kind, generation, envelope digest and details digest. The code is the first 10 bytes of
 * HMAC-SHA-256 over a canonical encoding of that set, under a key derived with HKDF-SHA-256 from the active master key
 * (salt {@code keynest-state/v1}, info {@code keynest-anchor/v1/confirm}), shown as 16 base32 characters (80 bits).
 * A database writer sees every input but not the key, so it can neither predict the code nor search for other changes
 * that give the same one.
 *
 * <p>
 * As for keyring codes (D18), the code never reaches the log: {@link #issue} writes it to
 * {@code anchor/codes/reanchor.code} in the state directory (a {@code 0700} directory, a {@code 0600} file, replaced
 * atomically), and {@link #remove} deletes the file once its code is used. A stale file does no harm: the confirmed
 * start recomputes the code from the set it finds.
 */
public final class AnchorConfirmation {

  /** The code's length in base32 characters. */
  public static final int CODE_LENGTH = 16;
  static final String DIRECTORY = "codes";
  static final String FILE = "reanchor.code";
  private static final int CODE_BYTES = 10;
  private static final byte[] SALT = "keynest-state/v1".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] INFO = "keynest-anchor/v1/confirm".getBytes(StandardCharsets.US_ASCII);
  /** Opens the MAC input, so a later encoding cannot be mistaken for this one. */
  private static final byte[] SET_LABEL = "keynest-anchor/v1/confirm-set".getBytes(StandardCharsets.US_ASCII);
  private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  private static final Pattern CODE = Pattern.compile("[A-Z2-7]{" + CODE_LENGTH + "}");

  private final StateDirectory stateDirectory;
  private final AnchorMasterKeys masterKeys;

  AnchorConfirmation(StateDirectory stateDirectory, AnchorMasterKeys masterKeys) {
    this.stateDirectory = Objects.requireNonNull(stateDirectory, "stateDirectory");
    this.masterKeys = Objects.requireNonNull(masterKeys, "masterKeys");
  }

  /** The code for {@code set} under the active master key. */
  public String code(MismatchSet set) {
    byte[] masterKey = masterKeys.keyCopy(masterKeys.activeKeyId())
      .orElseThrow(() -> new AnchorLogException(AnchorLogException.Reason.UNVERIFIABLE));
    byte[] key = null;
    byte[] mac = null;
    try {
      key = AnchorKeys.hkdf(SALT, masterKey, INFO, AnchorKeys.KEY_LENGTH);
      mac = AnchorKeys.hmac(key, set.encode());
      return base32(Arrays.copyOf(mac, CODE_BYTES));
    } finally {
      Arrays.fill(masterKey, (byte) 0);
      if (key != null)
        Arrays.fill(key, (byte) 0);
      if (mac != null)
        Arrays.fill(mac, (byte) 0);
    }
  }

  /**
   * Whether {@code candidate}, as an operator typed it (case and surrounding space ignored), equals {@code expected},
   * compared in constant time. A value that is not shaped like a code never matches.
   */
  public static boolean matches(String expected, String candidate) {
    if (candidate == null)
      return false;
    String normalized = candidate.strip().toUpperCase(Locale.ROOT);
    return CODE.matcher(normalized).matches() && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
      normalized.getBytes(StandardCharsets.US_ASCII));
  }

  /** Writes {@code code} to the code file, replacing an earlier one, and returns the file's path. */
  public Path issue(String code) {
    if (!CODE.matcher(code).matches())
      throw new IllegalArgumentException("not a confirmation code");
    String content = "# Keynest rollback anchor one-time code (ADR-0025). Starting Keynest once with "
      + "keynest.vault.anchor.reanchor set to the code below accepts the database as it is now.\n" + "code=" + code
      + "\n";
    byte[] bytes = content.getBytes(StandardCharsets.US_ASCII);
    try {
      stateDirectory.writeAtomically(file(), bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
    return file();
  }

  /** Deletes the code file, if there is one. */
  public void remove() {
    stateDirectory.delete(file());
  }

  /** Where {@link #issue} writes the code. */
  public Path file() {
    return stateDirectory.subdirectory(stateDirectory.subdirectory(AnchorLog.DIRECTORY), DIRECTORY).resolve(FILE);
  }

  private static String base32(byte[] bytes) {
    StringBuilder out = new StringBuilder(CODE_LENGTH);
    int buffer = 0;
    int bits = 0;
    for (byte b : bytes) {
      buffer = (buffer << 8) | (b & 0xff);
      bits += 8;
      while (bits >= 5) {
        out.append(ALPHABET.charAt((buffer >>> (bits - 5)) & 31));
        bits -= 5;
      }
    }
    return out.toString();
  }

  /**
   * What a start found that the anchor cannot vouch for: the input of a confirmation code. Users and items are encoded
   * in UUID order whatever order they were added in.
   */
  public static final class MismatchSet {

    private static final byte NO_LOG = 0;
    private static final byte VERIFIED_LOG = 1;
    private static final byte UNVERIFIABLE_LOG = 2;

    private final Map<UUID, byte[]> positions = new TreeMap<>();
    private final Map<UUID, Map<UUID, byte[]>> items = new TreeMap<>();

    /** The user has rows but no log. */
    public void noLog(UUID userId) {
      position(userId, ByteBuffer.allocate(1).put(NO_LOG).array());
    }

    /** The user's log verified; its position is its last sequence number and MAC. */
    public void verifiedLog(AnchorState state) {
      position(state.userId(), ByteBuffer.allocate(1 + Long.BYTES + AnchorKeys.MAC_LENGTH).put(VERIFIED_LOG)
        .putLong(state.lastSequence()).put(state.lastMac()).array());
    }

    /** The user's log names a master key the keyring lacks; its position is the SHA-256 of the file. */
    public void unverifiableLog(UUID userId, byte[] fileDigest) {
      if (fileDigest.length != AnchorItemState.DIGEST_LENGTH)
        throw new IllegalArgumentException("file digest must be 32 bytes");
      position(userId, ByteBuffer.allocate(1 + fileDigest.length).put(UNVERIFIABLE_LOG).put(fileDigest).array());
    }

    /**
     * A row of {@code userId}, whose log position must already be set, that the anchor cannot vouch for: {@code kind}
     * is the caller's fixed code for how it differs, {@code state} the row's state, or the anchored state for a row that
     * is gone.
     */
    public void item(UUID userId, UUID itemId, int kind, AnchorItemState state) {
      if (!positions.containsKey(userId))
        throw new IllegalStateException("log position first");
      if (kind < 0 || kind > 255)
        throw new IllegalArgumentException("kind must fit one byte");
      byte[] entry = ByteBuffer.allocate(1 + Long.BYTES + 2 * AnchorItemState.DIGEST_LENGTH).put((byte) kind)
        .putLong(state.generation()).put(state.envelopeDigestForEncoding()).put(state.detailsDigestForEncoding())
        .array();
      if (items.get(userId).put(itemId, entry) != null)
        throw new IllegalStateException("item added twice");
    }

    public boolean isEmpty() {
      return positions.isEmpty();
    }

    /** The affected users, in UUID order. */
    public List<UUID> users() {
      return new ArrayList<>(positions.keySet());
    }

    private void position(UUID userId, byte[] position) {
      if (positions.putIfAbsent(userId, position) != null)
        throw new IllegalStateException("user added twice");
      items.put(userId, new TreeMap<>());
    }

    byte[] encode() {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      out.writeBytes(SET_LABEL);
      out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(positions.size()).array());
      for (Map.Entry<UUID, byte[]> user : positions.entrySet()) {
        out.writeBytes(uuid(user.getKey()));
        out.writeBytes(user.getValue());
        Map<UUID, byte[]> rows = items.get(user.getKey());
        out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(rows.size()).array());
        for (Map.Entry<UUID, byte[]> row : rows.entrySet()) {
          out.writeBytes(uuid(row.getKey()));
          out.writeBytes(row.getValue());
        }
      }
      return out.toByteArray();
    }

    private static byte[] uuid(UUID id) {
      return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }
  }
}
