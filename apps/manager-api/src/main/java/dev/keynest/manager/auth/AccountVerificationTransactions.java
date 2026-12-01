package dev.keynest.manager.auth;

import dev.keynest.manager.auth.verification.VerificationMailbox;
import dev.keynest.manager.auth.verification.VerificationRequest;
import dev.keynest.manager.auth.verification.VerificationRequest.OwnerBinding;
import dev.keynest.manager.auth.verification.VerificationRequest.Purpose;
import dev.keynest.manager.auth.verification.VerificationStore;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.util.Arrays;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

/** Short account transactions only; passwords and SMTP never execute while these locks are held. */
@Service
public class AccountVerificationTransactions {
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final VerificationStore store;
  private final Clock clock;

  public AccountVerificationTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    VerificationStore store, Clock clock) {
    this.users = users;
    this.sessions = sessions;
    this.em = em;
    this.store = store;
    this.clock = clock;
  }

  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public void activate(char[] token, String passwordHash) {
    try {
      var request = store.consume(token, Purpose.NEW_ACCOUNT, null)
        .orElseThrow(AccountVerificationTransactions::invalidLink);
      var mailbox = VerificationMailbox.parse(request.deliveryAddress());
      if (!mailbox.identity().equals(request.recipient()))
        throw invalidLink();
      users.saveAndFlush(
        UserAccount.verified(UUID.randomUUID(), mailbox.identity(), mailbox.delivery(), passwordHash, clock.instant()));
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (DataIntegrityViolationException collision) {
      throw invalidLink();
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }

  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public VerificationStore.Admission requestOwner(UUID ownerId, String verifiedHash, String digest,
    String trustedClient) {
    return requestOwnerForSession(new OwnerBinding(ownerId, digest), verifiedHash, trustedClient);
  }

  /** Internal resolved-session entry point; no HTTP transport selector or password-proof bypass. */
  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public VerificationStore.Admission requestOwnerForSession(OwnerBinding binding, String verifiedHash,
    String trustedClient) {
    try {
      fresh();
      if (binding == null)
        throw denied();
      UserAccount owner = lock(binding.ownerId());
      if (!owner.getPasswordHash().equals(verifiedHash))
        throw denied();
      active(binding);
      if (owner.isEmailVerified())
        return VerificationStore.Admission.INVALID_BINDING;
      VerificationMailbox mailbox;
      try {
        mailbox = VerificationMailbox.parse(owner.getEmail());
      } catch (IllegalArgumentException invalid) {
        throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
          "verification unavailable for current address");
      }
      return store.admit(
        new VerificationRequest(Purpose.EXISTING_OWNER, mailbox.identity(), mailbox.delivery(), binding),
        trustedClient);
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw unavailable();
    }
  }

  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public void confirmOwner(UUID ownerId, String digest, char[] token) {
    try {
      confirmOwnerForSession(new OwnerBinding(ownerId, digest), token);
    } finally {
      if (token != null)
        Arrays.fill(token, '\0');
    }
  }

  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public void confirmOwnerForSession(OwnerBinding binding, char[] token) {
    try {
      fresh();
      if (binding == null)
        throw denied();
      UserAccount owner = lock(binding.ownerId());
      active(binding);
      var request = store.consume(token, Purpose.EXISTING_OWNER, binding)
        .orElseThrow(AccountVerificationTransactions::invalidLink);
      em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
      if (!owner.isActivationEligible())
        throw denied();
      // Expiry is rechecked just before mutation, even if the preceding database work waited.
      active(binding);
      owner.confirmEmail(request.deliveryAddress(), clock.instant());
      em.flush();
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw unavailable();
    } finally {
      if (token != null)
        Arrays.fill(token, '\0');
    }
  }

  private UserAccount lock(UUID ownerId) {
    UserAccount owner = users.findForPolicyUpdate(ownerId).orElseThrow(AccountVerificationTransactions::denied);
    em.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
    if (!owner.isActivationEligible())
      throw denied();
    return owner;
  }
  private void fresh() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
      || TransactionSynchronizationManager.isCurrentTransactionReadOnly())
      throw unavailable();
    // Declared isolation does not replace an ambient transaction's isolation. Refuse a stale snapshot.
    em.unwrap(org.hibernate.Session.class).doWork(connection -> {
      if (connection.getTransactionIsolation() != java.sql.Connection.TRANSACTION_READ_COMMITTED)
        throw unavailable();
    });
  }
  private void active(OwnerBinding binding) {
    AuthSession session = sessions.findByTokenDigest(binding.sessionDigest())
      .orElseThrow(AccountVerificationTransactions::denied);
    // A second repository lookup may return a cached entity; refresh persisted provenance/expiry too.
    em.refresh(session);
    if (!binding.ownerId().equals(session.getUserId()) || !session.matchesTransport(binding.transport())
      || session.isExpired(clock.instant()))
      throw denied();
  }
  static ResponseStatusException invalidLink() {
    return new ResponseStatusException(HttpStatus.BAD_REQUEST, "verification link unavailable");
  }
  static ResponseStatusException unavailable() {
    return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "verification unavailable");
  }
  private static ResponseStatusException denied() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable");
  }
}
