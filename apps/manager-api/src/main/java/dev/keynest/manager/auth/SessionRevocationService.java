package dev.keynest.manager.auth;

import dev.keynest.manager.security.PasswordHashingService;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Consumes the caller-owned password; does no password work while holding the account lock. */
@Service
public class SessionRevocationService {
  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final SessionRevocationTransactions transactions;
  private final OwnerSessionProof proof;
  private final Semaphore slot = new Semaphore(1);

  public SessionRevocationService(AuthService auth, PasswordHashingService passwords,
    SessionRevocationTransactions transactions, OwnerSessionProof proof) {
    this.auth = auth;
    this.passwords = passwords;
    this.transactions = transactions;
    this.proof = proof;
  }

  public void revokeAll(String authorization, char[] password) {
    admitted(password, () -> {
      UserAccount owner = auth.requireUser(authorization);
      String verifiedHash = owner.getPasswordHash();
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(owner.getId()), password, verifiedHash)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "password verification failed");
      }
      // Same normalization as AuthService; requireUser has already validated this bearer.
      String token = authorization.trim();
      if (token.regionMatches(true, 0, "Bearer ", 0, 7))
        token = token.substring(7).trim();
      transactions.revoke(owner.getId(), verifiedHash, SessionTokenDigest.digest(token));
    });
  }

  /** Internal typed authority only; the future outer caller must already enforce Origin and maintained CSRF. */
  public void revokeAuthenticated(AuthenticatedSession acting, char[] password) {
    try {
      admitted(password, () -> proof.verify(acting, password, hash -> {
        transactions.revokeAuthenticated(acting, hash);
        return null;
      }));
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "session revocation unavailable");
    }
  }

  private void admitted(char[] password, Runnable action) {
    boolean admitted = false;
    try {
      if (password == null || password.length == 0 || password.length > 32768)
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid request");
      if (!(admitted = slot.tryAcquire()))
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "busy");
      action.run();
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
      if (admitted)
        slot.release();
    }
  }
}
