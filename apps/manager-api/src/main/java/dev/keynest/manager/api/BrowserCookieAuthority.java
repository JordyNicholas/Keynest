package dev.keynest.manager.api;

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

  record Result(Outcome outcome, UserAccount account) {
  }

  private final BrowserCsrfComponents csrf;
  private final AuthenticatedSessionResolver sessions;
  private final AuthService accounts;

  BrowserCookieAuthority(BrowserCsrfComponents csrf, AuthenticatedSessionResolver sessions, AuthService accounts) {
    this.csrf = csrf;
    this.sessions = sessions;
    this.accounts = accounts;
  }

  Result authenticate(HttpServletRequest request, HttpServletResponse response) throws IOException {
    Optional<BrowserCredentialParser.Candidate> candidate;
    try {
      candidate = BrowserCredentialParser.parse(List.of(), Collections.list(request.getHeaders("Cookie")));
    } catch (IllegalArgumentException ambiguous) {
      return new Result(Outcome.NONE, null);
    }
    if (candidate.isEmpty() || candidate.orElseThrow().channel() != BrowserCredentialParser.Channel.BROWSER_COOKIE)
      return new Result(Outcome.NONE, null);
    var session = BrowserSessionResolver.resolve(candidate.orElseThrow(), sessions);
    if (session.isEmpty())
      return new Result(Outcome.NONE, null);
    if (!csrf.verify(request, response, candidate.orElseThrow()))
      return new Result(Outcome.REFUSED, null);
    return accounts.account(session.orElseThrow().ownerId()).filter(UserAccount::isActivationEligible)
      .map(account -> new Result(Outcome.AUTHENTICATED, account)).orElse(new Result(Outcome.NONE, null));
  }
}
