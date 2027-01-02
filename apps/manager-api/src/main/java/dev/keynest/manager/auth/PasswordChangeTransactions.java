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
import org.springframework.web.server.ResponseStatusException;

@Service
public class PasswordChangeTransactions {
  private final UserAccountRepository users;
  private final AuthSessionRepository sessions;
  private final EntityManager em;
  private final RunTokens runTokens;
  private final HelperEndings helpers;

  public PasswordChangeTransactions(UserAccountRepository users, AuthSessionRepository sessions, EntityManager em,
    RunTokens runTokens, HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.users = users;
    this.sessions = sessions;
    this.em = em;
  }

  @Transactional(timeout = 10)
  public AuthService.AuthResponse replace(UUID owner, String verifiedHash, String actingDigest, String newHash) {
    UserAccount current = users.findForPolicyUpdate(owner).orElseThrow(PasswordChangeTransactions::denied);
    em.refresh(current, LockModeType.PESSIMISTIC_WRITE);
    if (!verifiedHash.equals(current.getPasswordHash()))
      throw denied();
    AuthSession acting = sessions.findByTokenDigest(actingDigest).filter(AuthSession::isBearer)
      .orElseThrow(PasswordChangeTransactions::denied);
    if (!owner.equals(acting.getUserId()) || acting.isExpired(Instant.now()))
      throw denied();
    current.replacePasswordHash(newHash);
    sessions.deleteForOwner(owner);
    sessions.deleteSecondFactorChallenges(owner);
    // ADR-0043 §5: what signs the owner out elsewhere also ends their run tokens.
    runTokens.endAll(owner);
    // ADR-0047 §7: and their helpers and every permission to ask for a run.
    helpers.endAll(owner);
    sessions.endAgentConnections(owner, Instant.now());
    var replacement = AuthSessionIssuer.issue(current, sessions);
    em.flush();
    return replacement;
  }

  private static ResponseStatusException denied() {
    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "session unavailable");
  }
}
