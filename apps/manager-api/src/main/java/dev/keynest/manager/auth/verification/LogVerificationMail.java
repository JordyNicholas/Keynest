package dev.keynest.manager.auth.verification;

import java.net.URI;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Development-only transport (ADR-0023 §5): writes each verification link, including its raw token, to the
 * application log instead of sending mail. This is the second named exception to the no-raw-tokens-in-logs rule
 * (AGENTS.md). It is accepted only with the {@code dev} profile active, {@code prod} and {@code production} inactive
 * (the same production names as the vault-key check), no SMTP
 * settings, and a loopback {@code http} Web origin; any other combination fails startup, because a log transport in
 * the wrong environment would leak activation links. The origin check catches misconfiguration; it does not prove the
 * server is unreachable from other machines.
 */
public final class LogVerificationMail implements VerificationMail, AutoCloseable {
  static final String TRANSPORT = "keynest.verification-mail.transport";
  private static final String PREFIX = "keynest.verification-mail.";
  private static final Set<String> SMTP_SETTINGS = Set.of("host", "port", "username", "password", "sender", "tls-mode");
  private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]");
  private static final Logger LOG = LoggerFactory.getLogger("keynest.dev-mail");
  private final String origin;

  private LogVerificationMail(String origin) {
    this.origin = origin;
  }

  /**
   * Returns {@code true} when the deployment asks for the log transport, {@code false} for SMTP (unset or
   * {@code smtp}). Any other value fails startup rather than silently falling back.
   */
  static boolean requested(Function<String, String> properties) {
    String transport = properties.apply(TRANSPORT);
    if (transport == null || transport.isEmpty() || transport.equals("smtp"))
      return false;
    if (transport.equals("log"))
      return true;
    throw new IllegalStateException("Unsupported keynest.verification-mail.transport; use smtp or log");
  }

  /** Validates every precondition, then logs the WARN banner. Fails startup on any other combination. */
  static LogVerificationMail create(Function<String, String> properties, Predicate<String> activeProfile) {
    if (!activeProfile.test("dev") || activeProfile.test("prod") || activeProfile.test("production"))
      throw refused("requires the dev profile and must not run with prod or production");
    for (String name : SMTP_SETTINGS) {
      String value = properties.apply(PREFIX + name);
      if (value != null && !value.isEmpty())
        throw refused("cannot be combined with SMTP settings");
    }
    String origin = loopbackOrigin(properties.apply(PREFIX + "web-origin"));
    if (origin == null)
      throw refused("requires keynest.verification-mail.web-origin to be http://localhost, http://127.0.0.1 or "
        + "http://[::1] (any port)");
    LOG.warn("DEVELOPMENT MAIL TRANSPORT ENABLED: verification links, including their tokens, are written to this "
      + "log instead of being sent. Anyone who can read this log can activate pending signups. Never use this "
      + "outside local development.");
    return new LogVerificationMail(origin);
  }

  static String loopbackOrigin(String value) {
    if (value == null || value.length() > 4096 || value.chars().anyMatch(c -> c < 33 || c == 127))
      return null;
    try {
      URI web = URI.create(value);
      String host = web.getHost();
      if (!"http".equals(web.getScheme()) || host == null || !LOOPBACK.contains(host) || web.getRawUserInfo() != null
        || web.getRawQuery() != null || web.getRawFragment() != null
        || !(web.getRawPath().isEmpty() || web.getRawPath().equals("/")) || web.getPort() == 0 || web.getPort() > 65535
        || web.getPort() < -1)
        return null;
      return "http://" + host + (web.getPort() == -1 ? "" : ":" + web.getPort());
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private static IllegalStateException refused(String reason) {
    return new IllegalStateException("The development log mail transport " + reason);
  }

  @Override
  public Readiness readiness() {
    return Readiness.READY;
  }

  @Override
  public Result send(VerificationDelivery delivery, BooleanSupplier stillEligible) {
    if (delivery.closed() || !stillEligible.getAsBoolean())
      return Result.SUPPRESSED;
    String purpose = delivery.request().purpose().name();
    try {
      delivery.useToken(token -> LOG.warn("DEVELOPMENT MAIL for {} ({}): {}/verify-email#purpose={}&token={}",
        delivery.request().deliveryAddress(), purpose, origin, purpose, new String(token)));
    } catch (IllegalStateException closed) {
      return Result.SUPPRESSED;
    }
    return Result.SENT;
  }

  @Override
  public void close() {
    // Nothing to release: no sockets, threads or retained secrets.
  }

  @Override
  public String toString() {
    return "LogVerificationMail[redacted]";
  }
}
