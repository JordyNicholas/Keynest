package dev.keynest.manager.auth;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.UUID;

public interface AuthSessionRepository extends JpaRepository<AuthSession, UUID> {
  Optional<AuthSession> findByTokenDigest(String tokenDigest);
  void deleteByTokenDigest(String tokenDigest);

  @Modifying
  @Query("delete from AuthSession s where s.tokenDigest = :digest and s.transportKind = 'BEARER'")
  int deleteBearerByTokenDigest(@Param("digest") String digest);

  @Modifying
  @Query("delete from AuthSession s where s.tokenDigest = :digest and s.transportKind = 'BROWSER_COOKIE'")
  int deleteBrowserByTokenDigest(@Param("digest") String digest);

  /** Rollback of browser sessions (#461): every browser session, whatever its owner or expiry. */
  @Modifying
  @Query("delete from AuthSession s where s.transportKind = 'BROWSER_COOKIE'")
  int deleteAllBrowserSessions();

  @Modifying
  @Query("delete from AuthSession s where s.userId = :owner")
  int deleteForOwner(@Param("owner") UUID owner);

  /**
   * Ends the owner's open second-factor sign-in challenges (ADR-0029), alongside {@link #deleteForOwner} whenever a
   * password change or sign-out everywhere ends the owner's sessions.
   */
  @Modifying
  @Query(value = "DELETE FROM second_factor_challenges WHERE owner_id = :owner", nativeQuery = true)
  int deleteSecondFactorChallenges(@Param("owner") UUID owner);

  /**
   * Ends the owner's connected AI agents (ADR-0044 §4) and erases their digests, alongside {@link #deleteForOwner}
   * whenever a password change or sign-out everywhere ends the owner's sessions. The clean-up job records the endings.
   */
  @Modifying
  @Query(value = "UPDATE agent_connections SET ended_at = :now, end_reason = 'OWNER_SIGNED_OUT', code_digest = NULL, "
    + "code_challenge = NULL, token_digest = NULL WHERE owner_id = :owner AND ended_at IS NULL", nativeQuery = true)
  int endAgentConnections(@Param("owner") UUID owner, @Param("now") Instant now);

  /** A completed browser sign-in opens approving an AI agent again after wrong answers (ADR-0044 §4). */
  @Modifying
  @Query(value = "UPDATE users SET agent_wrong_answers = 0 WHERE id = :owner AND agent_wrong_answers > 0", nativeQuery = true)
  int reopenAgentApproval(@Param("owner") UUID owner);

  /** Signing out ends the saved-key confirmations of all the owner's browser sessions (ADR-0041 §5). */
  @Modifying
  @Query(value = "DELETE FROM browser_session_ai_confirmations WHERE owner_id = :owner", nativeQuery = true)
  int endAiKeyConfirmations(@Param("owner") UUID owner);

  @Query("select s.id from AuthSession s where s.expiresAt <= :cutoff order by s.expiresAt, s.id")
  List<UUID> findExpiredIds(@Param("cutoff") Instant cutoff, Pageable page);

  @Modifying
  @Query("delete from AuthSession s where s.id in :ids and s.expiresAt <= :cutoff")
  int deleteExpiredIds(@Param("ids") List<UUID> ids, @Param("cutoff") Instant cutoff);
}
