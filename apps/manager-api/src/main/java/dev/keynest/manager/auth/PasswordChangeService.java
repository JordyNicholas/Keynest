package dev.keynest.manager.auth;

import dev.keynest.manager.security.PasswordHashingService;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Password work precedes the parent lock; both caller-owned buffers are consumed on every exit. */
@Service
public class PasswordChangeService {
  private final AuthService auth;
  private final PasswordHashingService passwords;
  private final PasswordChangeTransactions transactions;
  private final OwnerSessionProof proof;
  private final BrowserSessionTransactions browser;
  private final Semaphore slot = new Semaphore(1);

  public PasswordChangeService(AuthService auth, PasswordHashingService passwords,
    PasswordChangeTransactions transactions, OwnerSessionProof proof, BrowserSessionTransactions browser) {
    this.auth = auth;
    this.passwords = passwords;
    this.transactions = transactions;
    this.proof = proof;
    this.browser = browser;
  }

  public AuthService.AuthResponse change(String authorization, char[] currentPassword, char[] newPassword) {
    return admitted(currentPassword, newPassword, () -> {
      UserAccount owner = auth.requireUser(authorization);
      String verifiedHash = owner.getPasswordHash();
      if (!passwords.verifyAndClear(PasswordHashingService.Work.owner(owner.getId()), currentPassword, verifiedHash)) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "password verification failed");
      }
      String newHash = passwords.hashAndClear(PasswordHashingService.Work.owner(owner.getId()), newPassword);
      String token = authorization.trim();
      if (token.regionMatches(true, 0, "Bearer ", 0, 7))
        token = token.substring(7).trim();
      return transactions.replace(owner.getId(), verifiedHash, SessionTokenDigest.digest(token), newHash);
    });
  }

  /** Internal cookie path only. Origin/CSRF admission and bounded bodies are prerequisites, not supplied here. */
  public BrowserSessionGrant changeBrowser(AuthenticatedSession acting, char[] currentPassword, char[] newPassword,
    Supplier<char[]> generateNonce) {
    var pending = new AtomicReference<BrowserSessionGrant>();
    boolean handedOff = false;
    try {
      var grant = admitted(currentPassword, newPassword, () -> {
        if (acting == null || acting.transport() != SessionTransport.BROWSER_COOKIE)
          throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable");
        if (generateNonce == null)
          throw new IllegalArgumentException("Managed nonce generator required");
        return proof.verify(acting, currentPassword, hash -> {
          String newHash = passwords.hashAndClear(PasswordHashingService.Work.owner(acting.ownerId()), newPassword);
          var issued = browser.replacePassword(acting, hash, newHash, generateNonce)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable"));
          pending.set(issued);
          return issued;
        });
      });
      handedOff = true;
      return grant;
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "password replacement unavailable");
    } finally {
      if (!handedOff && pending.get() != null)
        pending.get().close();
    }
  }

  private <T> T admitted(char[] currentPassword, char[] newPassword, Supplier<T> action) {
    boolean admitted = false;
    try {
      if (currentPassword == newPassword || currentPassword == null || currentPassword.length == 0
        || currentPassword.length > 32768 || newPassword == null || newPassword.length > 32768
        || Character.codePointCount(newPassword, 0, newPassword.length) < AuthService.MIN_MASTER_PASSWORD_LENGTH
        || blank(newPassword))
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid request");
      if (!(admitted = slot.tryAcquire()))
        throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "busy");
      return action.get();
    } finally {
      if (currentPassword != null)
        Arrays.fill(currentPassword, '\0');
      if (newPassword != null)
        Arrays.fill(newPassword, '\0');
      if (admitted)
        slot.release();
    }
  }

  private static boolean blank(char[] value) {
    for (int index = 0; index < value.length;) {
      int point = Character.codePointAt(value, index);
      if (!Character.isWhitespace(point))
        return false;
      index += Character.charCount(point);
    }
    return true;
  }
}
