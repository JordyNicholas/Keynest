package dev.keynest.manager.agent;

import dev.keynest.manager.agent.AgentConnectionStore.End;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Agents an owner connected: exchange, use, hand back, disconnect, and the agents added by hand (ADR-0044). */
@Service
public class AgentConnections {
  /** The most live connections, and the most hand-added agents, per owner. */
  public static final int MAX_CONNECTIONS = 10;
  public static final int MAX_ADDED = 10;
  static final int LISTED_ENDED = 50;
  private static final Pattern SPACES = Pattern.compile("\\s+");

  public record Summary(UUID id, String name, boolean known, Instant approvedAt, Instant expiresAt, boolean waiting,
    LocalDate lastUsedOn, Instant endedAt, String endReason) {
  }

  public record Added(UUID id, String clientId, String name, String returnAddress, Instant addedAt) {
  }

  public enum ExchangeError {
    INVALID_REQUEST, INVALID_CLIENT, INVALID_GRANT, INVALID_TARGET, UNSUPPORTED_GRANT_TYPE
  }

  /** Either a token or an error; the caller is set when the event may name the owner. */
  public record Exchange(ExchangeError error, String token, long expiresIn, AgentCaller caller) {
    private static Exchange refused(ExchangeError error) {
      return new Exchange(error, null, 0, null);
    }

    @Override
    public String toString() {
      return "AgentExchange[" + (error == null ? "issued" : error) + "]";
    }
  }

  public enum AddError {
    NAME, RETURN_ADDRESS, TOO_MANY
  }

  public record AddResult(AddError error, Added added) {
  }

  private final AgentConnectionStore store;
  private final AgentAddresses addresses;
  private final Clock clock;
  private final OwnerLock owners;
  private final TransactionTemplate transactions;

  AgentConnections(AgentConnectionStore store, AgentAddresses addresses, Clock clock, OwnerLock owners,
    PlatformTransactionManager manager) {
    this.store = store;
    this.addresses = addresses;
    this.clock = clock;
    this.owners = owners;
    this.transactions = new TransactionTemplate(manager);
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(10);
  }

  // ---- the agent's side ----------------------------------------------------------------------------------------------

  /**
   * Exchanges a one-time code for the connection's token. A wrong secret, agent or address is refused and leaves the code
   * as it was. The right secret a second time ends the connection: both the code and the secret were copied.
   */
  public Exchange exchange(FormFields fields) {
    if (fields.has("client_secret") || fields.has("client_assertion"))
      return Exchange.refused(ExchangeError.INVALID_CLIENT);
    String grantType = fields.get("grant_type");
    if (fields.anyRepeated() || grantType == null)
      return Exchange.refused(ExchangeError.INVALID_REQUEST);
    if (!grantType.equals("authorization_code"))
      return Exchange.refused(ExchangeError.UNSUPPORTED_GRANT_TYPE);
    String code = fields.get("code");
    String clientId = fields.get("client_id");
    String verifier = fields.get("code_verifier");
    if (code == null || clientId == null || verifier == null)
      return Exchange.refused(ExchangeError.INVALID_REQUEST);
    if (!addresses.resource().equals(fields.get("resource")))
      return Exchange.refused(ExchangeError.INVALID_TARGET);
    if (!AgentSecrets.isCode(code))
      return Exchange.refused(ExchangeError.INVALID_GRANT);
    Exchange result = transactions
      .execute(status -> exchange(code, clientId, verifier, fields.get("redirect_uri"), fields.has("redirect_uri")));
    return result == null ? Exchange.refused(ExchangeError.INVALID_GRANT) : result;
  }

  private Exchange exchange(String code, String clientId, String verifier, String returnAddress,
    boolean returnAddressSent) {
    var found = store.lockByCode(AgentSecrets.digest(code)).orElse(null);
    if (found == null || !found.connection().clientId().equals(clientId)
      || returnAddressSent && !found.connection().returnAddress().equals(returnAddress)
      || !AgentSecrets.proves(verifier, found.challenge()))
      return Exchange.refused(ExchangeError.INVALID_GRANT);
    var connection = found.connection();
    var caller = new AgentCaller(connection.id(), connection.ownerId());
    Instant now = clock.instant();
    if (connection.exchangedAt() != null) {
      store.end(connection.ownerId(), connection.id(), End.CODE_REUSED, false, now);
      return new Exchange(ExchangeError.INVALID_GRANT, null, 0, caller);
    }
    if (!connection.resource().equals(addresses.resource()) || !allowed(connection))
      return Exchange.refused(ExchangeError.INVALID_GRANT);
    String token = AgentSecrets.newToken();
    if (!store.exchange(connection.id(), AgentSecrets.digest(token), now))
      return Exchange.refused(ExchangeError.INVALID_GRANT);
    return new Exchange(null, token, Math.max(1, Duration.between(now, connection.expiresAt()).toSeconds()), caller);
  }

  /** The agent behind a token, read fresh for every request, so an ending works on the next one. */
  public Optional<AgentCaller> authenticate(String token) {
    if (!AgentSecrets.isToken(token))
      return Optional.empty();
    Instant now = clock.instant();
    return store.byToken(AgentSecrets.digest(token), now)
      .filter(connection -> connection.resource().equals(addresses.resource()) && allowed(connection))
      .map(connection -> {
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (connection.lastUsedOn() == null || connection.lastUsedOn().isBefore(today))
          store.used(connection.id(), today);
        return new AgentCaller(connection.id(), connection.ownerId());
      });
  }

  /** An agent hands its token back. Empty when there was no such live connection; the agent isn't told. */
  public Optional<AgentCaller> handBack(String token) {
    if (!AgentSecrets.isToken(token))
      return Optional.empty();
    Instant now = clock.instant();
    return store.byToken(AgentSecrets.digest(token), now)
      .filter(connection -> store.end(connection.ownerId(), connection.id(), End.SIGNED_OUT, true, now))
      .map(connection -> new AgentCaller(connection.id(), connection.ownerId()));
  }

  /** Whether this call is the connection's first of this tool in this hour, and so goes into the events table. */
  public boolean firstThisHour(AgentCaller caller, AgentTool tool) {
    return store.firstThisHour(caller.connectionId(), tool, clock.instant().truncatedTo(ChronoUnit.HOURS));
  }

  private boolean allowed(AgentConnectionStore.Connection connection) {
    return connection.addedClient() == null
      ? KnownAgents.find(connection.clientId()).isPresent()
      : store.client(connection.ownerId(), connection.addedClient()).isPresent();
  }

  // ---- the owner's side ----------------------------------------------------------------------------------------------

  public List<Summary> list(UUID owner) {
    Instant now = clock.instant();
    return store.list(owner, LISTED_ENDED).stream().map(connection -> summary(connection, now)).toList();
  }

  /** A live connection of an agent on the owner's own computer, which an owner may let ask for runs (ADR-0047 §3). */
  public record OnThisComputer(UUID id, String name, Instant approvedAt, Instant expiresAt) {
  }

  /**
   * The owner's agents that collected their token and get their answers on the computer they run on. One that a company
   * hosts isn't among them, because its one-time code went to another computer.
   */
  public List<OnThisComputer> onThisComputer(UUID owner) {
    Instant now = clock.instant();
    return store.list(owner, 0).stream()
      .filter(one -> one.endedAt() == null && one.exchangedAt() != null && one.expiresAt().isAfter(now)
        && one.resource().equals(addresses.resource()) && allowed(one)
        && ReturnAddress.parse(one.returnAddress()).filter(ReturnAddress::local).isPresent())
      .map(one -> new OnThisComputer(one.id(), one.name(), one.approvedAt(), one.expiresAt())).toList();
  }

  /**
   * For a step that rests on the connection: an ending at the same moment comes before it or after it. Called under the
   * owner's lock, which disconnecting doesn't take, and before {@link #onThisComputer}.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void hold(UUID owner, UUID id) {
    store.lock(owner, id);
  }

  public int live(UUID owner, String clientId) {
    return store.live(owner, clientId, clock.instant());
  }

  public enum Disconnect {
    ENDED, ENDED_BEFORE, NOT_FOUND
  }

  public Disconnect disconnect(UUID owner, UUID id) {
    if (store.end(owner, id, End.DISCONNECTED, true, clock.instant()))
      return Disconnect.ENDED;
    return store.owned(owner, id) ? Disconnect.ENDED_BEFORE : Disconnect.NOT_FOUND;
  }

  public List<Added> added(UUID owner) {
    return store.clients(owner).stream().map(AgentConnections::added).toList();
  }

  public AddResult add(UUID owner, String name, String returnAddress) {
    String clean = name(name);
    if (clean == null)
      return new AddResult(AddError.NAME, null);
    if (ReturnAddress.parse(returnAddress).isEmpty())
      return new AddResult(AddError.RETURN_ADDRESS, null);
    var result = new AtomicReference<>(new AddResult(AddError.TOO_MANY, null));
    owners.locked(owner, () -> {
      if (store.clients(owner).size() >= MAX_ADDED)
        return;
      var client = new AgentConnectionStore.Client(UUID.randomUUID(), owner, clean, returnAddress,
        clock.instant().truncatedTo(ChronoUnit.MICROS));
      store.insertClient(client);
      result.set(new AddResult(null, added(client)));
    });
    return result.get();
  }

  /** Removes a hand-added agent and ends its connections; false when the owner has no such agent. */
  public boolean remove(UUID owner, UUID addedClient) {
    var removed = new AtomicReference<>(false);
    owners.locked(owner, () -> {
      if (!store.deleteClient(owner, addedClient))
        return;
      store.endForClient(owner, addedClient, clock.instant());
      removed.set(true);
    });
    return removed.get();
  }

  private static Added added(AgentConnectionStore.Client client) {
    return new Added(client.id(), AgentRequests.addedClientId(client.id()), client.name(), client.returnAddress(),
      client.createdAt());
  }

  /** An ending that the clean-up job hasn't written yet shows as ended already. */
  private static Summary summary(AgentConnectionStore.Connection connection, Instant now) {
    boolean waiting = connection.endedAt() == null && connection.exchangedAt() == null;
    Instant ended = connection.endedAt();
    String reason = connection.endReason();
    if (ended == null && waiting && !connection.codeExpiresAt().isAfter(now)) {
      ended = connection.codeExpiresAt();
      reason = End.NEVER_USED.name();
    } else if (ended == null && !connection.expiresAt().isAfter(now)) {
      ended = connection.expiresAt();
      reason = End.EXPIRED.name();
    }
    return new Summary(connection.id(), connection.name(), connection.addedClient() == null, connection.approvedAt(),
      connection.expiresAt(), waiting && ended == null, connection.lastUsedOn(), ended, reason);
  }

  /** 1 to 64 characters with no control or invisible formatting characters, which could disguise a name. */
  static String name(String name) {
    if (name == null)
      return null;
    String clean = SPACES.matcher(name.strip()).replaceAll(" ");
    if (clean.isEmpty() || clean.length() > 64)
      return null;
    return clean.codePoints().anyMatch(c -> switch (Character.getType(c)) {
      case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
        Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
      default -> false;
    }) ? null : clean;
  }
}
