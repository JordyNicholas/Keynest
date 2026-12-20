package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.UserAccount;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Cookie authority for cookie-eligible owner routes (#413 slice 3, COOKIE_RUNTIME_CONTRACT): exactly one session cookie,
 * resolved freshly, then the matching CSRF header on every use, reads included. Registered only when browser sessions
 * are enabled. Ambiguous credentials were already refused by {@link BrowserCredentialBoundaryFilter}.
 */
final class BrowserCookieAuthority {
  /** Outcome; when {@code REFUSED} the response (403/503) has already been written with a fixed body. */
  enum Outcome {
    NONE, REFUSED, AUTHENTICATED
  }

  record Result(Outcome outcome, UserAccount account, AuthenticatedSession session) {
  }

  private final String origin;
  private final BrowserCsrfComponents csrf;
  private final AuthenticatedSessionResolver sessions;
  private final AuthService accounts;

  /** {@code origin} is the canonical configured browser origin, validated at startup; never a request value. */
  BrowserCookieAuthority(String origin, BrowserCsrfComponents csrf, AuthenticatedSessionResolver sessions,
    AuthService accounts) {
    this.origin = java.util.Objects.requireNonNull(origin);
    this.csrf = csrf;
    this.sessions = sessions;
    this.accounts = accounts;
  }

  Result authenticate(HttpServletRequest request, HttpServletResponse response) throws IOException {
    Optional<BrowserCredentialParser.Candidate> candidate;
    try {
      candidate = BrowserCredentialParser.parse(List.of(), Collections.list(request.getHeaders("Cookie")));
    } catch (IllegalArgumentException ambiguous) {
      return new Result(Outcome.NONE, null, null);
    }
    if (candidate.isEmpty() || candidate.orElseThrow().channel() != BrowserCredentialParser.Channel.BROWSER_COOKIE)
      return new Result(Outcome.NONE, null, null);
    // Contract: every cookie use must come from the configured origin (required on unsafe methods) and, when Fetch
    // Metadata is present, from a same-origin fetch. Checked before any state is read.
    if (!sameOrigin(request))
      return refuse(response, 403);
    try {
      var session = BrowserSessionResolver.resolve(candidate.orElseThrow(), sessions);
      if (session.isEmpty())
        return new Result(Outcome.NONE, null, null);
      if (!csrf.verify(request, response, candidate.orElseThrow()))
        return new Result(Outcome.REFUSED, null, null);
      var account = accounts.account(session.orElseThrow().ownerId()).filter(UserAccount::isActivationEligible);
      if (account.isEmpty())
        return new Result(Outcome.NONE, null, null);
      // ADR-0033 §2: an owner request keeps the session alive for the idle limit, never past its total lifetime.
      if (!sessions.extend(session.orElseThrow()))
        return new Result(Outcome.NONE, null, null);
      return new Result(Outcome.AUTHENTICATED, account.orElseThrow(), session.orElseThrow());
    } catch (RuntimeException unavailable) {
      // No framework, SQL or credential diagnostic escapes this boundary.
      return refuse(response, 503);
    }
  }

  private boolean sameOrigin(HttpServletRequest request) {
    boolean safe = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
    List<String> origins = Collections.list(request.getHeaders("Origin"));
    if (origins.size() > 1 || (!safe && origins.isEmpty()) || (!origins.isEmpty() && !origin.equals(origins.get(0))))
      return false;
    String site = single(request, "Sec-Fetch-Site");
    String mode = single(request, "Sec-Fetch-Mode");
    String dest = single(request, "Sec-Fetch-Dest");
    // A duplicated header reads as "!", which no accepted value equals, so duplicates are refused.
    return (site == null || "same-origin".equals(site))
      && (mode == null || "cors".equals(mode) || "same-origin".equals(mode)) && (dest == null || "empty".equals(dest))
      && request.getHeader("Sec-Fetch-User") == null;
  }

  /** The single value, {@code null} when absent, or {@code "!"} when duplicated. */
  private static String single(HttpServletRequest request, String name) {
    List<String> values = Collections.list(request.getHeaders(name));
    return values.isEmpty() ? null : values.size() == 1 ? values.get(0) : "!";
  }

  private static Result refuse(HttpServletResponse response, int status) throws IOException {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
    response.setStatus(status);
    response.setContentType("application/json");
    response.getWriter()
      .write(status == 403 ? "{\"error\":\"browser_request_forbidden\"}" : "{\"error\":\"browser_unavailable\"}");
    return new Result(Outcome.REFUSED, null, null);
  }
}
