package dev.keynest.manager.auth;

import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.server.ResponseStatusException;

/** Fresh transaction boundary after password work; shares the parent lock with sign-in issuance. */
@Service
public class SessionRevocationTransactions {
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final OwnerSessionProof proof;
  private final RunTokens runTokens;
  private final HelperEndings helpers;

  public SessionRevocationTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    OwnerSessionProof proof, RunTokens runTokens, HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.users = users;
    this.sessions = sessions;
    this.em = em;
    this.proof = proof;
  }

  /** Caller verified outside this transaction. Lock/refresh and exact namespace checks repeat before deletion. */
  @Transactional(timeout = 10, isolation = Isolation.READ_COMMITTED)
  public void revokeAuthenticated(AuthenticatedSession acting, String verifiedHash) {
    try {
      if (acting == null || verifiedHash == null)
        throw denied();
      var current = users.findForPolicyUpdate(acting.ownerId()).orElseThrow(SessionRevocationTransactions::denied);
      em.refresh(current, LockModeType.PESSIMISTIC_WRITE);
      if (!current.isActivationEligible() || !verifiedHash.equals(current.getPasswordHash())
        || !proof.current(acting, verifiedHash))
        throw denied();
      sessions.deleteForOwner(acting.ownerId());
      sessions.deleteSecondFactorChallenges(acting.ownerId());
      // ADR-0043 §5: signing out everywhere also ends the owner's run tokens.
      runTokens.endAll(acting.ownerId());
      // ADR-0047 §7: and their helpers and every permission to ask for a run.
      helpers.endAll(acting.ownerId());
      sessions.endAgentConnections(acting.ownerId(), Instant.now());
      em.flush();
    } catch (ResponseStatusException fixed) {
      throw fixed;
    } catch (RuntimeException failure) {
      throw new IllegalStateException("Session revocation unavailable");
    }
  }

  @Transactional(timeout = 10)
  public void revoke(UUID owner, String verifiedHash, String actingDigest) {
    UserAccount current = users.findForPolicyUpdate(owner).orElseThrow(SessionRevocationTransactions::denied);
    em.refresh(current, LockModeType.PESSIMISTIC_WRITE);
    if (!verifiedHash.equals(current.getPasswordHash()))
      throw denied();
    AuthSession acting = sessions.findByTokenDigest(actingDigest).filter(AuthSession::isBearer)
      .orElseThrow(SessionRevocationTransactions::denied);
    if (!owner.equals(acting.getUserId()) || acting.isExpired(Instant.now()))
      throw denied();
    sessions.deleteForOwner(owner);
    sessions.deleteSecondFactorChallenges(owner);
    runTokens.endAll(owner);
    helpers.endAll(owner);
    sessions.endAgentConnections(owner, Instant.now());
    em.flush();
  }

  private static ResponseStatusException denied() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable");
  }
}
