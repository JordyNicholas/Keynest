package dev.keynest.manager.agent;

import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * The rows behind connected agents (ADR-0044 §7). A connection is live until {@code ended_at} is set, which also erases
 * its digests, or until it expires. Values are bound directly, so Spring JDBC's parameter TRACE log never shows one.
 */
@Component
final class AgentConnectionStore {
  /** Why a connection ended; the same names as the table's CHECK. */
  enum End {
    DISCONNECTED, SIGNED_OUT, EXPIRED, NEVER_USED, CODE_REUSED, OWNER_SIGNED_OUT, AGENT_REMOVED, ADDRESS_CHANGED, SWITCHED_OFF
  }

  record Client(UUID id, UUID ownerId, String name, String returnAddress, Instant createdAt) {
  }

  record Connection(UUID id, UUID ownerId, String clientId, UUID addedClient, String name, String resource,
    String returnAddress, Instant approvedAt, Instant expiresAt, Instant codeExpiresAt, Instant exchangedAt,
    LocalDate lastUsedOn, Instant endedAt, String endReason) {
  }

  /** What an approval stores; the code only as its digest. */
  record Approval(UUID id, UUID ownerId, String clientId, UUID addedClient, String name, String resource,
    String returnAddress, Instant approvedAt, Instant expiresAt, Instant codeExpiresAt, byte[] codeDigest,
    String codeChallenge) {
    @Override
    public String toString() {
      return "Approval[" + id + "]";
    }
  }

  private static final String COLUMNS = "c.id, c.owner_id, c.client_id, c.added_client, c.name, c.resource, "
    + "c.return_address, c.approved_at, c.expires_at, c.code_expires_at, c.exchanged_at, c.last_used_on, c.ended_at, "
    + "c.end_reason";
  private static final String LIVE = "ended_at IS NULL AND expires_at > ? AND (exchanged_at IS NOT NULL OR "
    + "code_expires_at > ?)";
  private static final String END = "UPDATE agent_connections SET ended_at = ?, end_reason = ?, end_recorded = ?, "
    + "code_digest = NULL, code_challenge = NULL, token_digest = NULL WHERE ended_at IS NULL AND ";
  private static final RowMapper<Connection> CONNECTION = (row, index) -> new Connection(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getString(3), row.getObject(4, UUID.class), row.getString(5), row.getString(6),
    row.getString(7), instant(row.getObject(8, OffsetDateTime.class)), instant(row.getObject(9, OffsetDateTime.class)),
    instant(row.getObject(10, OffsetDateTime.class)), instant(row.getObject(11, OffsetDateTime.class)),
    row.getObject(12, LocalDate.class), instant(row.getObject(13, OffsetDateTime.class)), row.getString(14));
  private static final RowMapper<Client> CLIENT = (row, index) -> new Client(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getString(3), row.getString(4), instant(row.getObject(5, OffsetDateTime.class)));

  private final JdbcTemplate jdbc;

  AgentConnectionStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  // ---- agents added by hand ------------------------------------------------------------------------------------------

  List<Client> clients(UUID owner) {
    return jdbc.query("SELECT id, owner_id, name, return_address, created_at FROM agent_clients WHERE owner_id = ? "
      + "ORDER BY created_at, id", values(owner), CLIENT);
  }

  Optional<Client> client(UUID owner, UUID id) {
    return jdbc.query(
      "SELECT id, owner_id, name, return_address, created_at FROM agent_clients WHERE owner_id = ? " + "AND id = ?",
      values(owner, id), CLIENT).stream().findFirst();
  }

  void insertClient(Client client) {
    jdbc.update("INSERT INTO agent_clients (id, owner_id, name, return_address, created_at) VALUES (?, ?, ?, ?, ?)",
      values(client.id(), client.ownerId(), client.name(), client.returnAddress(), at(client.createdAt())));
  }

  boolean deleteClient(UUID owner, UUID id) {
    return jdbc.update("DELETE FROM agent_clients WHERE owner_id = ? AND id = ?", values(owner, id)) == 1;
  }

  // ---- connections ---------------------------------------------------------------------------------------------------

  /** Live connections, counting approvals still waiting for their exchange. */
  int live(UUID owner, Instant now) {
    Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agent_connections WHERE owner_id = ? AND " + LIVE,
      Integer.class, owner, at(now), at(now));
    return count == null ? 0 : count;
  }

  int live(UUID owner, String clientId, Instant now) {
    Integer count = jdbc.queryForObject(
      "SELECT COUNT(*) FROM agent_connections WHERE owner_id = ? AND client_id = ? AND " + LIVE, Integer.class, owner,
      clientId, at(now), at(now));
    return count == null ? 0 : count;
  }

  /** Live ones first, then ended ones, the newest of each first. */
  List<Connection> list(UUID owner, int ended) {
    List<Connection> all = new java.util.ArrayList<>(jdbc.query("SELECT " + COLUMNS + " FROM agent_connections c "
      + "WHERE c.owner_id = ? AND c.ended_at IS NULL ORDER BY c.approved_at DESC, c.id", values(owner), CONNECTION));
    all.addAll(jdbc.query(
      "SELECT " + COLUMNS + " FROM agent_connections c WHERE c.owner_id = ? "
        + "AND c.ended_at IS NOT NULL ORDER BY c.ended_at DESC, c.id FETCH FIRST ? ROWS ONLY",
      values(owner, ended), CONNECTION));
    return all;
  }

  /** Waits for an ending of this connection that is under way, and makes a later one wait for the caller's transaction. */
  void lock(UUID owner, UUID id) {
    jdbc.queryForList("SELECT id FROM agent_connections WHERE owner_id = ? AND id = ? FOR UPDATE", UUID.class, owner,
      id);
  }

  boolean owned(UUID owner, UUID id) {
    return !jdbc.queryForList("SELECT 1 FROM agent_connections WHERE owner_id = ? AND id = ?", Integer.class, owner, id)
      .isEmpty();
  }

  void insert(Approval approval) {
    jdbc.update(
      "INSERT INTO agent_connections (id, owner_id, client_id, added_client, name, scope, resource, return_address, "
        + "approved_at, expires_at, code_expires_at, code_digest, code_challenge) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      values(approval.id(), approval.ownerId(), approval.clientId(), new Nullable(approval.addedClient(), Types.OTHER),
        approval.name(), AgentAddresses.SCOPE, approval.resource(), approval.returnAddress(), at(approval.approvedAt()),
        at(approval.expiresAt()), at(approval.codeExpiresAt()), approval.codeDigest(), approval.codeChallenge()));
  }

  /** The connection a code belongs to, locked, with the hash its agent sent; empty once the connection has ended. */
  Optional<Coded> lockByCode(byte[] codeDigest) {
    return jdbc.query(
      "SELECT " + COLUMNS + ", c.code_challenge FROM agent_connections c WHERE c.code_digest = ? "
        + "AND c.ended_at IS NULL FOR UPDATE",
      values((Object) codeDigest), (row, index) -> new Coded(CONNECTION.mapRow(row, index), row.getString(15))).stream()
      .findFirst();
  }

  record Coded(Connection connection, String challenge) {
  }

  /** Spends the code: only one exchange can change this row from not exchanged to exchanged. */
  boolean exchange(UUID id, byte[] tokenDigest, Instant now) {
    return jdbc.update(
      "UPDATE agent_connections SET exchanged_at = ?, token_digest = ? WHERE id = ? "
        + "AND exchanged_at IS NULL AND ended_at IS NULL AND code_expires_at > ? AND expires_at > ?",
      values(at(now), tokenDigest, id, at(now), at(now))) == 1;
  }

  /** The live connection of a token whose owner may still sign in. */
  Optional<Connection> byToken(byte[] tokenDigest, Instant now) {
    return jdbc.query(
      "SELECT " + COLUMNS + " FROM agent_connections c JOIN users u ON u.id = c.owner_id "
        + "WHERE c.token_digest = ? AND c.ended_at IS NULL AND c.expires_at > ? "
        + "AND (u.email_verified_at IS NOT NULL OR u.legacy_access_granted = TRUE)",
      values(tokenDigest, at(now)), CONNECTION).stream().findFirst();
  }

  /** Remembers the day of the last call; writes at most once a day. */
  void used(UUID id, LocalDate day) {
    jdbc.update(
      "UPDATE agent_connections SET last_used_on = ? WHERE id = ? AND (last_used_on IS NULL " + "OR last_used_on < ?)",
      values(day, id, day));
  }

  /** Whether this is the connection's first call of the tool in this hour, for every API instance together. */
  boolean firstThisHour(UUID id, AgentTool tool, Instant hour) {
    String column = switch (tool) {
      case BUILTIN_RULES -> "builtin_recorded_at";
      case WEBSITE_RULES -> "website_recorded_at";
      case STATUS -> "status_recorded_at";
    };
    return jdbc.update(
      "UPDATE agent_connections SET " + column + " = ? WHERE id = ? AND (" + column + " IS NULL OR " + column + " < ?)",
      values(at(hour), id, at(hour))) == 1;
  }

  // ---- endings -------------------------------------------------------------------------------------------------------

  /** {@code recorded} is true when the request that ends the connection records its own event. */
  boolean end(UUID owner, UUID id, End reason, boolean recorded, Instant now) {
    return jdbc.update(END + "owner_id = ? AND id = ?", values(at(now), reason.name(), recorded, owner, id)) == 1;
  }

  int endForClient(UUID owner, UUID addedClient, Instant now) {
    return jdbc.update(END + "owner_id = ? AND added_client = ?",
      values(at(now), End.AGENT_REMOVED.name(), false, owner, addedClient));
  }

  boolean anyLive() {
    return !jdbc.queryForList("SELECT 1 FROM agent_connections WHERE ended_at IS NULL FETCH FIRST 1 ROWS ONLY")
      .isEmpty();
  }

  int endAll(End reason, Instant now) {
    return jdbc.update(END + "1 = 1", values(at(now), reason.name(), false));
  }

  int endOtherAddresses(String resource, Instant now) {
    return jdbc.update(END + "resource <> ?", values(at(now), End.ADDRESS_CHANGED.name(), false, resource));
  }

  /** Ends the connections of known agents that this release no longer lists. */
  int endUnknownAgents(List<String> known, Instant now) {
    String marks = String.join(", ", java.util.Collections.nCopies(known.size(), "?"));
    Object[] bound = new Object[3 + known.size()];
    bound[0] = at(now);
    bound[1] = End.AGENT_REMOVED.name();
    bound[2] = false;
    for (int i = 0; i < known.size(); i++)
      bound[3 + i] = known.get(i);
    return jdbc.update(END + "added_client IS NULL AND client_id NOT IN (" + marks + ")", values(bound));
  }

  int endExpired(Instant now) {
    int unused = jdbc.update(END + "exchanged_at IS NULL AND code_expires_at <= ?",
      values(at(now), End.NEVER_USED.name(), false, at(now)));
    return unused + jdbc.update(END + "expires_at <= ?", values(at(now), End.EXPIRED.name(), false, at(now)));
  }

  /** Endings no request recorded yet: Keynest's own, and those of a password change or a sign-out everywhere. */
  List<Connection> unrecorded(int limit) {
    return jdbc.query("SELECT " + COLUMNS + " FROM agent_connections c WHERE c.ended_at IS NOT NULL "
      + "AND c.end_recorded = FALSE ORDER BY c.ended_at FETCH FIRST ? ROWS ONLY", values(limit), CONNECTION);
  }

  boolean markRecorded(UUID id) {
    return jdbc.update("UPDATE agent_connections SET end_recorded = TRUE WHERE id = ? AND end_recorded = FALSE",
      values(id)) == 1;
  }

  int deleteEndedBefore(Instant before) {
    return jdbc.update("DELETE FROM agent_connections WHERE ended_at < ? AND end_recorded = TRUE", values(at(before)));
  }

  // ---- wrong answers when approving ----------------------------------------------------------------------------------

  /** Counts an answer as wrong before it is checked; false when {@code limit} are counted already. */
  boolean reserveAnswer(UUID owner, int limit) {
    return jdbc.update(
      "UPDATE users SET agent_wrong_answers = agent_wrong_answers + 1 WHERE id = ? " + "AND agent_wrong_answers < ?",
      values(owner, limit)) == 1;
  }

  void releaseAnswer(UUID owner) {
    jdbc.update(
      "UPDATE users SET agent_wrong_answers = agent_wrong_answers - 1 WHERE id = ? " + "AND agent_wrong_answers > 0",
      values(owner));
  }

  void clearAnswers(UUID owner) {
    jdbc.update("UPDATE users SET agent_wrong_answers = 0 WHERE id = ? AND agent_wrong_answers > 0", values(owner));
  }

  /** A null value with the type its column needs. */
  private record Nullable(Object value, int type) {
  }

  private static PreparedStatementSetter values(Object... values) {
    return statement -> {
      for (int i = 0; i < values.length; i++) {
        Object value = values[i] instanceof Nullable nullable ? nullable.value() : values[i];
        if (value == null)
          statement.setNull(i + 1, ((Nullable) values[i]).type());
        else if (value instanceof byte[] bytes)
          statement.setBytes(i + 1, bytes);
        else
          statement.setObject(i + 1, value);
      }
    };
  }

  private static OffsetDateTime at(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
