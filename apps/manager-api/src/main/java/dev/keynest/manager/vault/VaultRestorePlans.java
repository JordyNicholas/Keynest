package dev.keynest.manager.vault;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import static dev.keynest.manager.vault.VaultRestoreFailure.Code.*;

/**
 * Single-use restore plans shared by every API instance (ADR-0027 §4). Each plan is stored under the SHA-256 of its
 * ticket and sealed with AES-256-GCM under a key derived from the ticket, so the database holds no file, plaintext
 * credential, raw session or readable plan, and a plan opens only when a request presents its ticket. Using a plan
 * reads its row, then deletes it with a condition on the owner and the binding. Rows never change, so only the
 * request whose delete removes the row gets the plan: a ticket works once across all instances, and a request with
 * another binding leaves the plan in place. At most {@value #MAX_PLANS} plans are open per installation,
 * each for five minutes of database time. When the database cannot answer, the request fails with
 * {@code RESTORE_FAILED} (503).
 */
@Component
public class VaultRestorePlans {
  static final int MAX_PLANS = 64;
  static final int LIFETIME_SECONDS = 300;
  static final String LABEL = "keynest restore plan v1";
  private static final int QUERY_TIMEOUT_SECONDS = 5;
  private static final int NONCE_LENGTH = 12;
  private static final int TAG_LENGTH = 16;
  private static final byte FORMAT = 1;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final SecureRandom random = new SecureRandom();

  @Autowired
  public VaultRestorePlans(DataSource dataSource, PlatformTransactionManager transactionManager) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.transactions = new TransactionTemplate(transactionManager);
    this.transactions.setTimeout(QUERY_TIMEOUT_SECONDS * 2);
  }

  public Ticket issue(Binding binding, VaultRestoreService.Preview preview) {
    byte[] secret = new byte[32];
    random.nextBytes(secret);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    byte[] ticketHash = sha256(token);
    byte[] bindingDigest = bindingDigest(binding);
    try {
      Instant expires = database(() -> transactions.execute(status -> {
        // The guard row serializes issuers on every instance, so the count below is exact.
        jdbc.queryForObject("SELECT id FROM restore_plan_guard WHERE id = 1 FOR UPDATE", Integer.class);
        jdbc.update("DELETE FROM restore_plans WHERE expires_at <= CURRENT_TIMESTAMP");
        Long open = jdbc.queryForObject("SELECT COUNT(*) FROM restore_plans", Long.class);
        if (open == null || open >= MAX_PLANS)
          throw new VaultRestoreFailure(RESTORE_BUSY);
        // PostgreSQL keeps microseconds, so the sealed expiry matches the stored one exactly. CURRENT_TIMESTAMP is
        // the transaction's start, before the guard wait, so under contention a plan lives up to the 10-second
        // transaction timeout less than five minutes, never more.
        Instant expiry = now().plusSeconds(LIFETIME_SECONDS).truncatedTo(ChronoUnit.MICROS);
        Plan plan = new Plan(binding, preview.snapshot(), preview.itemCount(), expiry, preview.decisions());
        byte[] sealed = seal(secret, ticketHash, binding.owner(), bindingDigest, expiry, plan);
        jdbc.update(
          "INSERT INTO restore_plans (ticket_hash, owner_id, binding_digest, expires_at, sealed) "
            + "VALUES (?, ?, ?, ?, ?)",
          ticketHash, binding.owner(), bindingDigest, OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC), sealed);
        return expiry;
      }));
      return new Ticket(token, expires, preview.itemCount(), preview.newItemCount(), preview.updatedItemCount(),
        preview.skippedCount(), preview.entries(), true);
    } finally {
      Arrays.fill(secret, (byte) 0);
    }
  }

  public Plan consume(String token, Binding binding) {
    if (token == null || !token.matches("[A-Za-z0-9_-]{43}"))
      throw new VaultRestoreFailure(RESTORE_PLAN_INVALID);
    byte[] secret = Base64.getUrlDecoder().decode(token);
    byte[] ticketHash = sha256(token);
    byte[] bindingDigest = bindingDigest(binding);
    try {
      Stored stored = database(() -> {
        List<Stored> rows = jdbc.query("SELECT sealed, expires_at FROM restore_plans WHERE " + MATCH,
          (result, row) -> new Stored(result.getBytes(1), result.getObject(2, OffsetDateTime.class).toInstant()),
          ticketHash, binding.owner(), bindingDigest);
        if (rows.isEmpty())
          return null;
        // Rows never change once written, so the request whose DELETE removes the row is the single winner.
        int removed = jdbc.update("DELETE FROM restore_plans WHERE " + MATCH, ticketHash, binding.owner(),
          bindingDigest);
        return removed == 1 ? rows.getFirst() : null;
      });
      if (stored == null)
        throw new VaultRestoreFailure(RESTORE_PLAN_INVALID);
      Plan plan = open(secret, ticketHash, binding.owner(), bindingDigest, stored.expiresAt(), stored.sealed());
      if (!plan.binding().equals(binding))
        throw new VaultRestoreFailure(RESTORE_PLAN_INVALID);
      return plan;
    } finally {
      Arrays.fill(secret, (byte) 0);
    }
  }

  /**
   * Removes plans whose five minutes have passed and returns how many. It takes the guard row like issuers do, so it
   * never deletes the same rows as an issuer in another order.
   */
  public int removeExpired() {
    return database(() -> transactions.execute(status -> {
      jdbc.queryForObject("SELECT id FROM restore_plan_guard WHERE id = 1 FOR UPDATE", Integer.class);
      return jdbc.update("DELETE FROM restore_plans WHERE expires_at <= CURRENT_TIMESTAMP");
    }));
  }

  public static Binding binding(String authorization, UserAccount owner) {
    // Match AuthService's existing normalization; this does not change session transport.
    String token = authorization.trim();
    if (token.regionMatches(true, 0, "Bearer ", 0, 7))
      token = token.substring(7).trim();
    return new Binding(owner.getId(), hash("restore.session\0" + token),
      hash("restore.credential\0" + owner.getPasswordHash()));
  }
  /**
   * Browser-cookie binding (#413 slice 7): the exact server-resolved session digest, domain-separated from bearer
   * bindings, and the credential version that was read fresh for it.
   */
  public static Binding browserBinding(AuthenticatedSession session, String currentHash) {
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE || currentHash == null)
      throw new VaultRestoreFailure(RESTORE_SESSION_REQUIRED);
    return new Binding(session.ownerId(), hash("restore.browser-session\0" + session.digest()),
      hash("restore.credential\0" + currentHash));
  }

  private static final String MATCH = "ticket_hash = ? AND owner_id = ? AND binding_digest = ? "
    + "AND expires_at > CURRENT_TIMESTAMP";

  private Instant now() {
    OffsetDateTime now = jdbc.queryForObject("SELECT CURRENT_TIMESTAMP", OffsetDateTime.class);
    if (now == null)
      throw new VaultRestoreFailure(RESTORE_FAILED);
    return now.toInstant();
  }

  private interface DatabaseWork<T> {
    T run();
  }

  /** Store, SQL or timeout failures stay a fixed 503 without detail; plan decisions pass through. */
  private static <T> T database(DatabaseWork<T> work) {
    try {
      return work.run();
    } catch (DataAccessException | TransactionException unavailable) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    }
  }

  static byte[] bindingDigest(Binding binding) {
    return sha256("restore.binding\0" + binding.owner() + "\0" + binding.session() + "\0" + binding.credential());
  }

  private byte[] seal(byte[] secret, byte[] ticketHash, UUID owner, byte[] bindingDigest, Instant expiry, Plan plan) {
    byte[] key = key(secret);
    byte[] plaintext = encode(plan);
    try {
      byte[] nonce = new byte[NONCE_LENGTH];
      random.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH * 8, nonce));
      cipher.updateAAD(associatedData(ticketHash, owner, bindingDigest, expiry));
      byte[] ciphertext = cipher.doFinal(plaintext);
      return ByteBuffer.allocate(1 + NONCE_LENGTH + ciphertext.length).put(FORMAT).put(nonce).put(ciphertext).array();
    } catch (GeneralSecurityException failure) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    } finally {
      Arrays.fill(key, (byte) 0);
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  private static Plan open(byte[] secret, byte[] ticketHash, UUID owner, byte[] bindingDigest, Instant expiry,
    byte[] sealed) {
    if (sealed == null || sealed.length < 1 + NONCE_LENGTH + TAG_LENGTH || sealed[0] != FORMAT)
      throw new VaultRestoreFailure(RESTORE_PLAN_INVALID);
    byte[] key = key(secret);
    byte[] plaintext = null;
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(TAG_LENGTH * 8, sealed, 1, NONCE_LENGTH));
      cipher.updateAAD(associatedData(ticketHash, owner, bindingDigest, expiry));
      plaintext = cipher.doFinal(sealed, 1 + NONCE_LENGTH, sealed.length - 1 - NONCE_LENGTH);
      return decode(plaintext, expiry);
    } catch (GeneralSecurityException | IOException | IllegalArgumentException failure) {
      // A changed row, expiry, owner or binding column, or another ticket: the plan does not open.
      throw new VaultRestoreFailure(RESTORE_PLAN_INVALID);
    } finally {
      Arrays.fill(key, (byte) 0);
      if (plaintext != null)
        Arrays.fill(plaintext, (byte) 0);
    }
  }

  /** The label, the row ID, the owner, the binding digest and the expiry: no stored column changes unnoticed. */
  private static byte[] associatedData(byte[] ticketHash, UUID owner, byte[] bindingDigest, Instant expiry) {
    byte[] label = LABEL.getBytes(StandardCharsets.US_ASCII);
    long micros = ChronoUnit.MICROS.between(Instant.EPOCH, expiry);
    return ByteBuffer.allocate(label.length + ticketHash.length + 16 + bindingDigest.length + 8).put(label)
      .put(ticketHash).putLong(owner.getMostSignificantBits()).putLong(owner.getLeastSignificantBits())
      .put(bindingDigest).putLong(micros).array();
  }

  /**
   * HKDF-SHA-256 (RFC 5869) of the ticket, with an empty salt and the label as info; one 32-byte block. The returned
   * array is cleared after use; copies held inside SecretKeySpec, Cipher and Mac cannot be cleared through the JCA.
   */
  static byte[] key(byte[] secret) {
    byte[] pseudoRandomKey = hmac(new byte[32], secret);
    byte[] info = LABEL.getBytes(StandardCharsets.US_ASCII);
    byte[] message = ByteBuffer.allocate(info.length + 1).put(info).put((byte) 1).array();
    try {
      return hmac(pseudoRandomKey, message);
    } finally {
      Arrays.fill(pseudoRandomKey, (byte) 0);
    }
  }

  private static byte[] hmac(byte[] key, byte[] message) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(message);
    } catch (GeneralSecurityException failure) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    }
  }

  private static byte[] encode(Plan plan) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeUuid(out, plan.binding().owner());
      out.writeUTF(plan.binding().session());
      out.writeUTF(plan.binding().credential());
      out.writeUTF(plan.snapshot());
      out.writeInt(plan.itemCount());
      out.writeInt(plan.decisions().size());
      for (VaultRestoreDecision decision : plan.decisions()) {
        out.writeInt(decision.sourceIndex());
        out.writeByte(switch (decision.action()) {
          case ADD -> 1;
          case IGNORE -> 2;
          case UPDATE -> 3;
        });
        out.writeBoolean(decision.targetId() != null);
        if (decision.targetId() != null)
          writeUuid(out, decision.targetId());
      }
    } catch (IOException failure) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    }
    return bytes.toByteArray();
  }

  private static void writeUuid(DataOutputStream out, UUID value) throws IOException {
    out.writeLong(value.getMostSignificantBits());
    out.writeLong(value.getLeastSignificantBits());
  }

  private static Plan decode(byte[] plaintext, Instant expiry) throws IOException {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(plaintext))) {
      Binding binding = new Binding(new UUID(in.readLong(), in.readLong()), in.readUTF(), in.readUTF());
      String snapshot = in.readUTF();
      int itemCount = in.readInt();
      int count = in.readInt();
      if (count < 0 || count > plaintext.length)
        throw new IOException("count");
      List<VaultRestoreDecision> decisions = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        int sourceIndex = in.readInt();
        VaultRestoreDecision.Action action = switch (in.readByte()) {
          case 1 -> VaultRestoreDecision.Action.ADD;
          case 2 -> VaultRestoreDecision.Action.IGNORE;
          case 3 -> VaultRestoreDecision.Action.UPDATE;
          default -> throw new IOException("action");
        };
        UUID target = in.readBoolean() ? new UUID(in.readLong(), in.readLong()) : null;
        decisions.add(new VaultRestoreDecision(sourceIndex, action, target));
      }
      if (in.available() != 0)
        throw new IOException("trailing");
      return new Plan(binding, snapshot, itemCount, expiry, decisions);
    }
  }

  private static byte[] sha256(String input) {
    byte[] value = input.getBytes(StandardCharsets.UTF_8);
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (GeneralSecurityException ignored) {
      throw new VaultRestoreFailure(RESTORE_FAILED);
    } finally {
      Arrays.fill(value, (byte) 0);
    }
  }

  private static String hash(String input) {
    return HexFormat.of().formatHex(sha256(input));
  }

  private record Stored(byte[] sealed, Instant expiresAt) {
  }

  public record Binding(UUID owner, String session, String credential) {
    @Override
    public String toString() {
      return "RestoreBinding[redacted]";
    }
  }
  public record Plan(Binding binding, String snapshot, int itemCount, Instant expiresAt,
    List<VaultRestoreDecision> decisions) {
    public Plan {
      decisions = List.copyOf(decisions);
    }
    @Override
    public String toString() {
      return "RestorePlan[redacted]";
    }
  }
  public record Ticket(String planId, Instant expiresAt, int itemCount, int newItemCount, int updatedItemCount,
    int skippedCount, List<VaultRestoreEntry> entries, boolean receivingPolicyUnchanged) {
    @Override
    public String toString() {
      return "RestoreTicket[redacted]";
    }
  }
}
