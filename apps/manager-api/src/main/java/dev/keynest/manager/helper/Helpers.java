package dev.keynest.manager.helper;

import dev.keynest.manager.helper.Confirmable.Refusal;
import dev.keynest.manager.helper.HelperRows.Helper;
import dev.keynest.manager.helper.HelperRows.Session;
import dev.keynest.manager.helper.HelperRows.SessionKind;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The owners' helpers, their start codes and their sessions (ADR-0047 §6). The owner confirms a start with a passkey and
 * gets a code that works once, for five minutes. The program exchanges it for a session of at most twelve hours, which
 * it keeps in memory only. Starting a helper again ends what it had at once. A session opens the helper's own routes and
 * nothing else. It gets logins only for a run that the owner approved ({@link Runs}). This package sits below sign-in,
 * whose transactions end sessions.
 */
@Service
public class Helpers {
  /** Helpers an owner can have. */
  public static final int MAX_PER_OWNER = 3;
  public static final Duration CODE_LIFETIME = Duration.ofMinutes(5);
  public static final Duration SESSION_LIFETIME = Duration.ofHours(12);
  /** What a session's seal holds: its content is in what it is bound to. */
  private static final byte[] MARK = {1};

  /** A helper as its owner sees it. {@code name} is {@code null} when its row can't be opened; it can be removed. */
  public record Listed(UUID id, String name, boolean waitingForCode, Instant startedAt, Instant expiresAt,
    Instant lastSeenAt) {
  }

  /** A start code, shown to its owner once. */
  public record StartCode(UUID helper, String name, String code, Instant expiresAt) {
    @Override
    public String toString() {
      return "StartCode[redacted]";
    }
  }

  /** A new session, given to the helper once. */
  public record Started(String session, String name, Instant expiresAt) {
    @Override
    public String toString() {
      return "StartedHelper[redacted]";
    }
  }

  /** The helper behind a session that a request presented, and its owner. */
  public record Caller(UUID helper, UUID owner) {
  }

  private final HelperStore store;
  private final HelperSeals seals;
  private final Runs runs;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final TransactionTemplate transaction;

  Helpers(HelperStore store, HelperSeals seals, Runs runs, SecurityEventLogger events, Clock clock,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.seals = seals;
    this.runs = runs;
    this.events = events;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(10);
  }

  // ---- the owner's side ----------------------------------------------------------------------------------------------

  public List<Listed> list(UUID owner) {
    Instant now = clock.instant();
    List<Session> sessions = store.sessions(owner);
    List<Listed> listed = new ArrayList<>();
    for (Helper helper : store.helpers(owner)) {
      Session session = sessions.stream()
        .filter(one -> one.helper().equals(helper.id()) && one.expiresAt().isAfter(now) && genuineNow(one)).findFirst()
        .orElse(null);
      String name = nameNow(helper);
      if (session == null)
        listed.add(new Listed(helper.id(), name, false, null, null, null));
      else
        listed.add(new Listed(helper.id(), name, session.kind() == SessionKind.CODE, session.startedAt(),
          session.expiresAt(), session.lastSeenAt()));
    }
    return listed;
  }

  /**
   * Starting the owner's helper {@code id}, or a new one called {@code name} when {@code id} is {@code null}. The passkey
   * confirms the name. The step makes the code and ends what the helper had; {@code AGENT_HELPER_START} is recorded when
   * the code is used, because that is when a helper starts.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Confirmable<StartCode> start(UUID owner, UUID id, String name) {
    List<Helper> helpers = store.helpers(owner);
    if (id != null) {
      Helper helper = helpers.stream().filter(one -> one.id().equals(id)).findFirst().orElse(null);
      String known = helper == null ? null : name(helper).orElse(null);
      if (known == null)
        return Confirmable.refused(Refusal.NOT_FOUND);
      return new Confirmable<>(null, new StepContent("helper").with(id).with(known).digest(),
        () -> newCode(owner, id, known));
    }
    String clean = HelperNames.clean(name);
    if (clean == null)
      return Confirmable.refused(Refusal.INVALID);
    if (helpers.stream().anyMatch(one -> name(one).filter(clean::equalsIgnoreCase).isPresent()))
      return Confirmable.refused(Refusal.NAME_TAKEN);
    if (helpers.size() >= MAX_PER_OWNER)
      return Confirmable.refused(Refusal.TOO_MANY);
    return new Confirmable<>(null, new StepContent("helper").with("new").with(clean).digest(), () -> {
      UUID made = UUID.randomUUID();
      byte[] sealed = seals.seal(HelperSeals.Kind.HELPER, owner, made, 1, Helper.BOUND, HelperNames.bytes(clean));
      store.insert(new Helper(made, owner, sealed, 1, clock.instant().truncatedTo(ChronoUnit.MICROS)));
      return newCode(owner, made, clean);
    });
  }

  private StartCode newCode(UUID owner, UUID helper, String name) {
    store.session(owner, helper).ifPresent(this::ended);
    String code = Secrets.random(Secrets.CODE);
    Session made = put(owner, helper, SessionKind.CODE, Secrets.codeDigest(code).orElseThrow(), CODE_LIFETIME, null);
    return new StartCode(helper, name, code, made.expiresAt());
  }

  /** Removes a helper with its tasks and ends its session; false when the owner has no such helper. */
  public boolean remove(UUID owner, UUID id) {
    return Boolean.TRUE.equals(transaction.execute(status -> {
      if (!store.lockOwner(owner))
        return false;
      store.session(owner, id).ifPresent(this::ended);
      return store.deleteHelper(owner, id);
    }));
  }

  // ---- the helper's side ---------------------------------------------------------------------------------------------

  /** Uses a start code. Empty for every code that doesn't work, whatever the reason. */
  public Optional<Started> exchange(String code) {
    byte[] digest = Secrets.codeDigest(code).orElse(null);
    if (digest == null)
      return Optional.empty();
    return Optional.ofNullable(transaction.execute(status -> {
      Session waiting = lock(digest, SessionKind.CODE).orElse(null);
      if (waiting == null)
        return null;
      String name = store.helper(waiting.owner(), waiting.helper()).flatMap(this::name).orElse(null);
      if (name == null)
        return null;
      String token = Secrets.random(Secrets.SESSION);
      Session made = put(waiting.owner(), waiting.helper(), SessionKind.SESSION,
        Secrets.sessionDigest(token).orElseThrow(), SESSION_LIFETIME, clock.instant());
      events.recordAgentRunStep(Action.AGENT_HELPER_START, 200, waiting.owner(), null);
      return new Started(token, name, made.expiresAt());
    }));
  }

  /** The digest that identifies a presented session token; empty when it doesn't have one's form. */
  public static Optional<byte[]> digestOf(String token) {
    return Secrets.sessionDigest(token);
  }

  /** Who a session seems to belong to, to count a request before anything is done for it. It proves nothing. */
  public Optional<Caller> find(byte[] digest) {
    Instant now = clock.instant();
    return store.byDigest(digest).filter(row -> row.kind() == SessionKind.SESSION && row.expiresAt().isAfter(now))
      .map(row -> new Caller(row.helper(), row.owner()));
  }

  /**
   * Does {@code work} for the helper behind this session, in one transaction under its owner's lock, which every ending
   * of the helper takes too. Empty when the session is unknown, over or ended, its owner may not sign in, or its row isn't what Keynest
   * sealed.
   */
  public <T> Optional<T> during(byte[] digest, Function<Caller, T> work) {
    return Optional.ofNullable(transaction.execute(status -> {
      Session session = lock(digest, SessionKind.SESSION).orElse(null);
      if (session == null)
        return null;
      // First, so that a helper that was silent for too long doesn't bring its runs back by asking again.
      runs.settle(session.owner());
      store.seen(session, clock.instant());
      return work.apply(new Caller(session.helper(), session.owner()));
    }));
  }

  /** The helper closed: its session ends. False when there was none. */
  public boolean end(byte[] digest) {
    return Boolean.TRUE.equals(transaction.execute(status -> {
      Session session = lock(digest, SessionKind.SESSION).orElse(null);
      if (session == null || !store.delete(session))
        return false;
      runs.ended(session);
      events.recordAgentRunStep(Action.AGENT_HELPER_END, 200, session.owner(), null);
      return true;
    }));
  }

  /** The live code or session with this digest, with its owner's lock held and its seal checked. */
  private Optional<Session> lock(byte[] digest, SessionKind kind) {
    UUID owner = store.byDigest(digest).map(Session::owner).orElse(null);
    if (owner == null || !store.lockEligibleOwner(owner))
      return Optional.empty();
    // Read again: an ending may have held the lock.
    Instant now = clock.instant();
    return store.byDigest(digest).filter(row -> row.owner().equals(owner) && row.kind() == kind)
      .filter(row -> row.expiresAt().isAfter(now)).filter(this::genuine);
  }

  // ---- shared --------------------------------------------------------------------------------------------------------

  private Session put(UUID owner, UUID helper, SessionKind kind, byte[] digest, Duration lasts, Instant seen) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
    Instant expires = now.plus(lasts);
    byte[] sealed = seals.seal(HelperSeals.Kind.SESSION, owner, helper, 1, Session.bound(kind, digest, now, expires),
      MARK.clone());
    var made = new Session(helper, owner, kind, digest, sealed, 1, now, expires, seen);
    store.replace(made);
    return made;
  }

  /** Ends what a helper had, in a step of its owner or of Keynest itself; only the end of a session is an event. */
  void ended(Session session) {
    if (!store.delete(session) || session.kind() != SessionKind.SESSION)
      return;
    runs.ended(session);
    events.recordAgentRunStep(Action.AGENT_HELPER_END, 0, session.owner(), null);
  }

  private boolean genuine(Session row) {
    return seals.genuine(row);
  }

  private boolean genuineNow(Session row) {
    try {
      return genuine(row);
    } catch (HelperSeals.Unavailable unopened) {
      return false;
    }
  }

  Optional<String> name(Helper row) {
    return seals.name(row);
  }

  private String nameNow(Helper row) {
    try {
      return name(row).orElse(null);
    } catch (HelperSeals.Unavailable unopened) {
      return null;
    }
  }
}
