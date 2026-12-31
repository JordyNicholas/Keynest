package dev.keynest.manager.auth;

import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.stereotype.Component;

/**
 * ADR-0041 §5: a browser session that proved an authenticator code or a passkey may use its owner's saved AI provider
 * keys for {@link #LIFETIME} or {@link #USES} uses, and save one for {@link #SAVE_WINDOW} after the account password was
 * proven with it. One row per session digest, deleted with the session. Kept in the database, so every API instance
 * shares it.
 */
@Component
public final class AiKeyConfirmations {
  public static final Duration LIFETIME = Duration.ofHours(12);
  public static final Duration SAVE_WINDOW = Duration.ofMinutes(5);
  public static final int USES = 50;

  /** A session's confirmation: until when saved keys can be used, how many uses are left, until when one can be saved. */
  public record Confirmation(Instant until, int usesLeft, Instant saveUntil) {
  }

  private final JdbcTemplate jdbc;
  private final Clock clock;

  AiKeyConfirmations(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** When this browser session started, read under its row lock; empty when the session is gone. */
  Optional<Instant> lockSession(AuthenticatedSession acting) {
    return jdbc.query(
      "SELECT created_at FROM auth_sessions WHERE token_digest = ? AND user_id = ? AND transport_kind = ? "
        + "FOR UPDATE",
      values(acting.digest(), acting.ownerId(), SessionTransport.BROWSER_COOKIE.name()),
      (row, index) -> row.getObject(1, OffsetDateTime.class).toInstant()).stream().findFirst();
  }

  /**
   * Records the confirmation on the session that replaces {@code acting}, and moves the old session's counted reveals
   * to it. Without a fresh password, what is left of an earlier save window moves too. The caller deletes the old
   * session afterwards, in the same transaction.
   */
  void confirm(AuthenticatedSession acting, String newDigest, boolean passwordProven) {
    Instant now = clock.instant();
    OffsetDateTime passwordProved = passwordProven
      ? at(now)
      : jdbc
        .query("SELECT password_proved_at FROM browser_session_ai_confirmations WHERE session_digest = ?",
          values(acting.digest()), (row, index) -> Optional.ofNullable(row.getObject(1, OffsetDateTime.class)))
        .stream().findFirst().flatMap(value -> value).orElse(null);
    jdbc.update("UPDATE browser_session_reveals SET session_digest = ? WHERE session_digest = ?",
      values(newDigest, acting.digest()));
    jdbc.update(
      "INSERT INTO browser_session_ai_confirmations (session_digest, owner_id, confirmed_at, password_proved_at, "
        + "uses_left) VALUES (?, ?, ?, ?, ?)",
      values(newDigest, acting.ownerId(), at(now), passwordProved, USES));
  }

  /** This session's confirmation while saved keys can be used with it. */
  public Optional<Confirmation> find(AuthenticatedSession session) {
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      return Optional.empty();
    Instant now = clock.instant();
    return jdbc.query(
      "SELECT confirmed_at, password_proved_at, uses_left FROM browser_session_ai_confirmations "
        + "WHERE session_digest = ? AND owner_id = ? AND confirmed_at > ?",
      values(session.digest(), session.ownerId(), at(now.minus(LIFETIME))), (row, index) -> {
        OffsetDateTime proved = row.getObject(2, OffsetDateTime.class);
        Instant saveUntil = proved == null ? null : proved.toInstant().plus(SAVE_WINDOW);
        return new Confirmation(row.getObject(1, OffsetDateTime.class).toInstant().plus(LIFETIME), row.getInt(3),
          saveUntil != null && saveUntil.isAfter(now) ? saveUntil : null);
      }).stream().findFirst();
  }

  /** Whether this session proved the password with a code or a passkey in the last five minutes. */
  public boolean maySave(AuthenticatedSession session) {
    return find(session).filter(found -> found.saveUntil() != null).isPresent();
  }

  /**
   * Counts one use, so requests sent at once cannot go past the limit. False when the session is not confirmed, or its
   * confirmation is used up or over.
   */
  public boolean countUse(AuthenticatedSession session) {
    return session != null && session.transport() == SessionTransport.BROWSER_COOKIE
      && jdbc.update(
        "UPDATE browser_session_ai_confirmations SET uses_left = uses_left - 1 "
          + "WHERE session_digest = ? AND owner_id = ? AND uses_left > 0 AND confirmed_at > ?",
        values(session.digest(), session.ownerId(), at(clock.instant().minus(LIFETIME)))) == 1;
  }

  /** Removes confirmations that are over; they are refused either way. */
  public int removeExpired() {
    return jdbc.update("DELETE FROM browser_session_ai_confirmations WHERE confirmed_at <= ?",
      at(clock.instant().minus(LIFETIME)));
  }

  /** Bound directly: Spring JDBC parameter TRACE logging must not print a session digest. */
  private static PreparedStatementSetter values(Object... values) {
    return statement -> {
      for (int i = 0; i < values.length; i++)
        if (values[i] == null)
          statement.setNull(i + 1, Types.TIMESTAMP_WITH_TIMEZONE);
        else
          statement.setObject(i + 1, values[i]);
    };
  }

  private static OffsetDateTime at(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
