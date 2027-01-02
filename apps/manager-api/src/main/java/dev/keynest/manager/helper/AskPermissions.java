package dev.keynest.manager.helper;

import dev.keynest.manager.helper.HelperRows.Ask;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <b>May ask to run tasks</b> (ADR-0047 §3): which connected agents may ask, and until when. It counts only while the
 * connection is live. Which connections can have it is the caller's to check.
 */
@Service
public class AskPermissions {
  /** How long it can last, in days. */
  public static final List<Integer> DAYS = List.of(1, 7);
  private static final byte[] MARK = {1};

  /** When an agent was allowed to ask, and when that ends. */
  public record Period(Instant allowedAt, Instant expiresAt) {
  }

  private final HelperStore store;
  private final HelperSeals seals;
  private final Runs runs;
  private final SecurityEventLogger events;
  private final Clock clock;
  private final TransactionTemplate transaction;

  AskPermissions(HelperStore store, HelperSeals seals, Runs runs, SecurityEventLogger events, Clock clock,
    PlatformTransactionManager transactions) {
    this.store = store;
    this.seals = seals;
    this.runs = runs;
    this.events = events;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setTimeout(10);
  }

  /** The owner's permissions that count now, by connection. */
  public Map<UUID, Period> current(UUID owner) {
    Map<UUID, Period> current = new HashMap<>();
    for (Ask row : store.asks(owner, clock.instant()))
      if (genuineNow(row))
        current.put(row.connection(), new Period(row.allowedAt(), row.expiresAt()));
    return current;
  }

  /**
   * Letting a connected agent ask for {@code days}, never past its connection's end. The passkey confirms the connection,
   * the agent's name as the owner was shown it, and the days.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Confirmable<Period> allow(UUID owner, UUID connection, String agent, Instant connectionEnds, int days) {
    if (!DAYS.contains(days))
      return Confirmable.refused(Confirmable.Refusal.INVALID);
    String content = new StepContent("ask").with(connection).with(agent).with(days).digest();
    return new Confirmable<>(null, content, () -> {
      Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
      Instant wanted = now.plus(days, ChronoUnit.DAYS);
      Instant latest = connectionEnds.truncatedTo(ChronoUnit.SECONDS);
      Instant expires = wanted.isBefore(latest) ? wanted : latest;
      byte[] sealed = seals.seal(HelperSeals.Kind.ASK, owner, connection, 1, Ask.bound(now, expires), MARK.clone());
      store.replace(new Ask(connection, owner, sealed, 1, now, expires));
      events.recordAgentRunStep(Action.AGENT_ASK_ALLOW, 200, owner, connection);
      return new Period(now, expires);
    });
  }

  /** Turns it off, with the requests that haven't started; false when it wasn't on. */
  public boolean disallow(UUID owner, UUID connection) {
    return Boolean.TRUE.equals(transaction.execute(status -> {
      if (!store.lockOwner(owner) || !store.deleteAsk(owner, connection))
        return false;
      // At once, so that turning it on again right away brings no request back.
      runs.withdraw(owner, run -> run.connection().equals(connection));
      return true;
    }));
  }

  private boolean genuineNow(Ask row) {
    try {
      return seals.genuine(row);
    } catch (HelperSeals.Unavailable unopened) {
      return false;
    }
  }
}
