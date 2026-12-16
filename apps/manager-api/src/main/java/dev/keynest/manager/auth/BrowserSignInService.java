package dev.keynest.manager.auth;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Internal password/admission composition; outer HTTP admission and bootstrap CSRF precede this call. */
@Service
public final class BrowserSignInService {
  private final AuthService signIns;
  private final BrowserSessionTransactions transactions;
  public BrowserSignInService(AuthService signIns, BrowserSessionTransactions transactions) {
    this.signIns = signIns;
    this.transactions = transactions;
  }
  public BrowserSessionGrant signIn(String email, String password, String bootstrapDigest, Supplier<char[]> nonce) {
    return signIn(email, password, LoginAttemptLimiter.UNKNOWN_CLIENT, bootstrapDigest, nonce);
  }

  /** {@code client} is the controller-resolved client address; it only selects a throttling bucket. */
  public BrowserSessionGrant signIn(String email, String password, String client, String bootstrapDigest,
    Supplier<char[]> nonce) {
    if (bootstrapDigest == null || !bootstrapDigest.matches("[0-9a-f]{64}") || nonce == null)
      throw new IllegalArgumentException("Invalid browser sign-in context");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Browser sign-in requires an independent context");
    var pending = new AtomicReference<BrowserSessionGrant>();
    boolean handedOff = false;
    try {
      var grant = signIns.withVerifiedSignIn(email, password, client, (owner, hash) -> {
        var issued = transactions.issue(owner, hash, bootstrapDigest, nonce)
          .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid credentials"));
        pending.set(issued);
        return issued;
      });
      handedOff = true;
      return grant;
    } catch (ResponseStatusException | BrowserSessionTransactions.SecondFactorRequired fixed) {
      // A second-factor challenge is a committed answer, not a failure: the filter sends it to the browser.
      throw fixed;
    } catch (RuntimeException failure) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "browser sign-in unavailable");
    } finally {
      if (!handedOff && pending.get() != null)
        pending.get().close();
    }
  }
}
