package dev.keynest.manager.agent;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.security.PasswordHashingService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-0044 §4: an owner approves an agent from a browser session with fresh proof, the password and, with two-step
 * sign-in on, a code or a passkey made for this step. Five wrong answers in a row close approving for the owner, in every
 * session and on every API instance, until the next browser sign-in. Each answer is counted before it is checked and
 * taken back unless it was wrong, so answers sent at once share the same five.
 */
@Service
public class AgentApprovals {
  public static final List<Integer> DAYS = List.of(1, 7, 30);
  static final int WRONG_ANSWERS = 5;
  static final Duration CODE_LIFETIME = Duration.ofSeconds(60);

  public enum Outcome {
    APPROVED, WRONG_PASSWORD, WRONG_CODE, WRONG_PASSKEY, CODE_ALREADY_USED, PASSKEY_REQUIRED, SECOND_STEP_NEEDED, CLOSED, LIMITED, TOO_MANY, SESSION_REQUIRED, INVALID, BUSY, UNAVAILABLE
  }

  /**
   * The complete address to go back to and the new connection, only when approved. {@code retryAfter}, in seconds, only
   * when this session gave too many wrong passwords.
   */
  public record Result(Outcome outcome, String location, UUID connection, String retryAfter) {
    private static Result of(Outcome outcome) {
      return new Result(outcome, null, null, null);
    }

    /** Never the location: it holds the one-time code. */
    @Override
    public String toString() {
      return "AgentApproval[" + outcome + "]";
    }
  }

  private record Stored(UUID connection, String code) {
    @Override
    public String toString() {
      return "Stored[" + connection + "]";
    }
  }

  private final OwnerSessionProof proof;
  private final SecondFactorService secondFactors;
  private final AgentConnectionStore store;
  private final AgentRequests requests;
  private final AgentAddresses addresses;
  private final Clock clock;

  AgentApprovals(OwnerSessionProof proof, SecondFactorService secondFactors, AgentConnectionStore store,
    AgentRequests requests, AgentAddresses addresses, Clock clock) {
    this.proof = proof;
    this.secondFactors = secondFactors;
    this.store = store;
    this.requests = requests;
    this.addresses = addresses;
    this.clock = clock;
  }

  /** {@code request} was just checked. The password is cleared on every exit. */
  public Result approve(AuthenticatedSession acting, AgentRequests.Request request, int days, char[] password,
    String code, String passkey) {
    boolean takeBack = false;
    UUID owner = acting.ownerId();
    try {
      if (acting.transport() != SessionTransport.BROWSER_COOKIE || !DAYS.contains(days)
        || code != null && passkey != null)
        return Result.of(Outcome.INVALID);
      if (!store.reserveAnswer(owner, WRONG_ANSWERS))
        return Result.of(Outcome.CLOSED);
      takeBack = true;
      Step step;
      try {
        step = proof.verify(acting, password, hash -> second(acting, hash, request, days, code, passkey));
      } catch (ResponseStatusException refused) {
        int status = refused.getStatusCode().value();
        takeBack = status != 403;
        // Too many wrong passwords in this session, on any route; this one wasn't looked at (ADR-0033 §2).
        if (status == 429)
          return new Result(Outcome.LIMITED, null, null, refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        return Result.of(status == 403
          ? Outcome.WRONG_PASSWORD
          : PasswordHashingService.isBusy(refused)
            ? Outcome.BUSY
            : status == 401 ? Outcome.SESSION_REQUIRED : status == 400 ? Outcome.INVALID : Outcome.UNAVAILABLE);
      }
      if (step.failure() != null)
        return Result.of(switch (step.failure().code()) {
          case SECOND_FACTOR_SESSION_REQUIRED -> Outcome.SESSION_REQUIRED;
          case SECOND_FACTOR_INVALID_REQUEST -> Outcome.INVALID;
          default -> Outcome.UNAVAILABLE;
        });
      return switch (step.proven().verdict()) {
        case NOT_NEEDED, CODE, PASSKEY -> {
          // The right answer set the count back to zero in the approving transaction.
          takeBack = false;
          Stored stored = step.proven().approved();
          yield stored == null
            ? Result.of(Outcome.TOO_MANY)
            : new Result(Outcome.APPROVED, requests.approvedLocation(request, stored.code()), stored.connection(),
              null);
        }
        case WRONG -> {
          takeBack = false;
          yield Result.of(passkey == null ? Outcome.WRONG_CODE : Outcome.WRONG_PASSKEY);
        }
        case MISSING -> Result.of(Outcome.SECOND_STEP_NEEDED);
        case ALREADY_USED -> Result.of(Outcome.CODE_ALREADY_USED);
        case PASSKEY_REQUIRED -> Result.of(Outcome.PASSKEY_REQUIRED);
      };
    } catch (RuntimeException unavailable) {
      // No SQL, session or credential detail leaves this boundary.
      return Result.of(Outcome.UNAVAILABLE);
    } finally {
      if (password != null)
        Arrays.fill(password, '\0');
      if (takeBack)
        release(owner);
    }
  }

  private record Step(SecondFactorService.AgentProof<Stored> proven, SecondFactorFailure failure) {
  }

  /** The password proof turns a failure inside it into "unavailable", so a refusal is carried out beside it. */
  private Step second(AuthenticatedSession acting, String verifiedHash, AgentRequests.Request request, int days,
    String code, String passkey) {
    try {
      return new Step(secondFactors.proveForAgent(acting.ownerId(), acting.digest(),
        new SecondFactorService.Proof(code, null, passkey), () -> {
          if (!proof.current(acting, verifiedHash))
            throw new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_SESSION_REQUIRED);
        }, () -> store(acting.ownerId(), request, days)), null);
    } catch (SecondFactorFailure refused) {
      return new Step(null, refused);
    }
  }

  /** Inside the owner-locked transaction; {@code null} when the owner has the most connections already. */
  private Stored store(UUID owner, AgentRequests.Request request, int days) {
    store.clearAnswers(owner);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    if (store.live(owner, now) >= AgentConnections.MAX_CONNECTIONS)
      return null;
    // Removed since the request was checked: removing takes the same lock.
    if (request.addedClient() != null && store.client(owner, request.addedClient()).isEmpty())
      throw new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_INVALID_REQUEST);
    String code = AgentSecrets.newCode();
    UUID id = UUID.randomUUID();
    store.insert(new AgentConnectionStore.Approval(id, owner, request.clientId(), request.addedClient(),
      request.agentName(), addresses.resource(), request.returnAddress(), now, now.plus(Duration.ofDays(days)),
      now.plus(CODE_LIFETIME), AgentSecrets.digest(code), request.challenge()));
    return new Stored(id, code);
  }

  private void release(UUID owner) {
    try {
      store.releaseAnswer(owner);
    } catch (RuntimeException unavailable) {
      // The answer stays counted, which is the safe side; the next right answer or sign-in clears it.
    }
  }
}
