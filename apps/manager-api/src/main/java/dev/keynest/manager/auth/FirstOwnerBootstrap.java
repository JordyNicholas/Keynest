package dev.keynest.manager.auth;

import dev.keynest.manager.auth.verification.VerificationMailbox;
import dev.keynest.manager.security.PasswordHashingService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * First-owner bootstrap (ADR-0023, #399). Open only while enabled, no claim row and no user exist, and this process's
 * token window is running. A single-row claim table gives exactly one winner and closes bootstrap durably.
 */
@Service
public class FirstOwnerBootstrap {
  static final long WINDOW_MINUTES = 60;
  private static final int TOKEN_LENGTH = 43;

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final PasswordHashingService passwords;
  private final BootstrapTokenAnnouncer announcer;
  private final boolean enabled;
  private final LongSupplier clock;
  private final SecureRandom random;
  private byte[] digest;
  private long windowStarted;
  private boolean open;

  @Autowired
  public FirstOwnerBootstrap(DataSource dataSource, PlatformTransactionManager transactionManager,
    PasswordHashingService passwords, BootstrapTokenAnnouncer announcer,
    @Value("${keynest.bootstrap.enabled:true}") boolean enabled) {
    this(dataSource, transactionManager, passwords, announcer, enabled, System::nanoTime, new SecureRandom());
  }

  FirstOwnerBootstrap(DataSource dataSource, PlatformTransactionManager transactionManager,
    PasswordHashingService passwords, BootstrapTokenAnnouncer announcer, boolean enabled, LongSupplier clock,
    SecureRandom random) {
    this.jdbc = new JdbcTemplate(dataSource);
    this.transactions = new TransactionTemplate(transactionManager);
    this.passwords = passwords;
    this.announcer = announcer;
    this.enabled = enabled;
    this.clock = clock;
    this.random = random;
  }

  /** Generates and announces a token once per process start while the installation is empty. */
  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (!enabled || digest != null || !installationEmpty())
      return;
    byte[] raw = new byte[32];
    random.nextBytes(raw);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    Arrays.fill(raw, (byte) 0);
    digest = sha256(token);
    windowStarted = clock.getAsLong();
    open = true;
    announcer.announce(token, WINDOW_MINUTES);
  }

  /** Cached; flips to closed once, on success or when the window ends. Never queries the database. */
  public synchronized boolean isOpen() {
    if (open && clock.getAsLong() - windowStarted >= TimeUnit.MINUTES.toNanos(WINDOW_MINUTES))
      close();
    return open;
  }

  public Outcome create(String token, String email, String password) {
    return create(token, email, password, null);
  }

  /** {@code client} is the controller-resolved client address; it only selects a password-work bucket. */
  public Outcome create(String token, String email, String password, String client) {
    if (!isOpen())
      return Outcome.CLOSED;
    if (token == null || token.length() != TOKEN_LENGTH || !matches(token))
      return Outcome.INVALID_TOKEN;
    String identity;
    try {
      identity = VerificationMailbox.parse(email).identity();
    } catch (IllegalArgumentException invalid) {
      return Outcome.INVALID_REQUEST;
    }
    if (password == null || password.length() > 32768 || password.isBlank()
      || password.codePointCount(0, password.length()) < AuthService.MIN_MASTER_PASSWORD_LENGTH)
      return Outcome.INVALID_REQUEST;
    // Hash outside the transaction, through the shared password-work admission.
    String hash = passwords.hashAndClear(PasswordHashingService.Work.anonymous(client), password.toCharArray());
    Boolean created;
    try {
      created = transactions.execute(status -> claim(identity, hash));
    } catch (DataIntegrityViolationException lost) {
      // A concurrent bootstrap inserted the claim row or the same email first. Other database errors propagate and
      // leave setup open, so a transient outage does not close it for the life of the process.
      created = Boolean.FALSE;
    }
    synchronized (this) {
      if (Boolean.TRUE.equals(created)) {
        close();
        return Outcome.CREATED;
      }
      close();
      return Outcome.CLOSED;
    }
  }

  private Boolean claim(String identity, String hash) {
    if (!installationEmpty())
      return Boolean.FALSE;
    UUID owner = UUID.randomUUID();
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) VALUES (?,?,?,?,TRUE)",
      owner, identity, hash, now);
    jdbc.update("INSERT INTO installation_bootstrap (id, owner_id, completed_at) VALUES (1, ?, ?)", owner, now);
    return Boolean.TRUE;
  }

  private boolean installationEmpty() {
    Integer claims = jdbc.queryForObject("SELECT COUNT(*) FROM installation_bootstrap", Integer.class);
    Integer users = jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class);
    return claims != null && claims == 0 && users != null && users == 0;
  }

  private synchronized boolean matches(String token) {
    return digest != null && MessageDigest.isEqual(digest, sha256(token));
  }

  private void close() {
    open = false;
    if (digest != null)
      Arrays.fill(digest, (byte) 0);
  }

  private static byte[] sha256(String value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("Bootstrap unavailable");
    }
  }

  public enum Outcome {
    CREATED, CLOSED, INVALID_TOKEN, INVALID_REQUEST
  }
}
