package dev.keynest.manager.helper;

import dev.keynest.manager.helper.HelperRows.Ask;
import dev.keynest.manager.helper.HelperRows.Helper;
import dev.keynest.manager.helper.HelperRows.Run;
import dev.keynest.manager.helper.HelperRows.RunState;
import dev.keynest.manager.helper.HelperRows.Session;
import dev.keynest.manager.helper.HelperRows.SessionKind;
import dev.keynest.manager.helper.HelperRows.Task;
import dev.keynest.manager.helper.HelperRows.TaskState;
import java.sql.Types;
import java.time.Instant;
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
 * The tables behind agent runs (ADR-0047, V36 and V37). Every change of one owner's rows runs under that owner's row lock, taken
 * first; only removing what is over and a start with the switch off take none. Values are bound directly, so Spring
 * JDBC's parameter TRACE log never shows one.
 */
@Component
final class HelperStore {
  private static final String HELPERS = "SELECT id, owner_id, sealed_details, row_version, created_at FROM agent_helpers";
  private static final String SESSIONS = "SELECT helper_id, owner_id, kind, digest, sealed_details, row_version, "
    + "started_at, expires_at, last_seen_at FROM agent_helper_sessions";
  private static final String TASKS = "SELECT id, owner_id, helper_id, state, sealed_details, row_version, reported_at, "
    + "allowed_at FROM agent_tasks";
  private static final String ASKS = "SELECT a.connection_id, a.owner_id, a.sealed_details, a.row_version, a.allowed_at, "
    + "a.expires_at FROM agent_ask_permissions a";
  private static final String RUNS = "SELECT id, owner_id, connection_id, helper_id, task_id, state, sealed_details, "
    + "row_version, asked_at, ends_at, approved_at, released_at, ended_at FROM agent_runs";
  private static final RowMapper<Helper> HELPER = (row, index) -> new Helper(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getBytes(3), row.getLong(4), instant(row.getObject(5, OffsetDateTime.class)));
  private static final RowMapper<Session> SESSION = (row, index) -> new Session(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), SessionKind.valueOf(row.getString(3)), row.getBytes(4), row.getBytes(5),
    row.getLong(6), instant(row.getObject(7, OffsetDateTime.class)), instant(row.getObject(8, OffsetDateTime.class)),
    instant(row.getObject(9, OffsetDateTime.class)));
  private static final RowMapper<Task> TASK = (row, index) -> new Task(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getObject(3, UUID.class), TaskState.valueOf(row.getString(4)), row.getBytes(5),
    row.getLong(6), instant(row.getObject(7, OffsetDateTime.class)), instant(row.getObject(8, OffsetDateTime.class)));
  private static final RowMapper<Ask> ASK = (row, index) -> new Ask(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getBytes(3), row.getLong(4), instant(row.getObject(5, OffsetDateTime.class)),
    instant(row.getObject(6, OffsetDateTime.class)));

  private static final RowMapper<Run> RUN = (row, index) -> new Run(row.getObject(1, UUID.class),
    row.getObject(2, UUID.class), row.getObject(3, UUID.class), row.getObject(4, UUID.class),
    row.getObject(5, UUID.class), RunState.valueOf(row.getString(6)), row.getBytes(7), row.getLong(8),
    instant(row.getObject(9, OffsetDateTime.class)), instant(row.getObject(10, OffsetDateTime.class)),
    instant(row.getObject(11, OffsetDateTime.class)), instant(row.getObject(12, OffsetDateTime.class)),
    instant(row.getObject(13, OffsetDateTime.class)));

  private final JdbcTemplate jdbc;

  HelperStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  // ---- the owner -----------------------------------------------------------------------------------------------------

  /** Takes the owner's row lock, as every write of an account does; false when the account is gone. */
  boolean lockOwner(UUID owner) {
    return !jdbc.query("SELECT id FROM users WHERE id = ? FOR UPDATE", values(owner), (row, index) -> row.getString(1))
      .isEmpty();
  }

  /** As {@link #lockOwner}, and the owner may still sign in. */
  boolean lockEligibleOwner(UUID owner) {
    return !jdbc.query(
      "SELECT id FROM users WHERE id = ? AND (email_verified_at IS NOT NULL OR legacy_access_granted = TRUE) FOR UPDATE",
      values(owner), (row, index) -> row.getString(1)).isEmpty();
  }

  // ---- helpers -------------------------------------------------------------------------------------------------------

  List<Helper> helpers(UUID owner) {
    return jdbc.query(HELPERS + " WHERE owner_id = ? ORDER BY created_at, id", values(owner), HELPER);
  }

  Optional<Helper> helper(UUID owner, UUID id) {
    return jdbc.query(HELPERS + " WHERE owner_id = ? AND id = ?", values(owner, id), HELPER).stream().findFirst();
  }

  void insert(Helper helper) {
    jdbc.update(
      "INSERT INTO agent_helpers (id, owner_id, sealed_details, row_version, created_at) VALUES (?, ?, ?, ?, ?)",
      values(helper.id(), helper.owner(), helper.sealed(), helper.version(), at(helper.createdAt())));
  }

  /** Its session and its tasks go with it. */
  boolean deleteHelper(UUID owner, UUID id) {
    return jdbc.update("DELETE FROM agent_helpers WHERE owner_id = ? AND id = ?", values(owner, id)) == 1;
  }

  boolean reseal(Helper helper, byte[] sealed, long version) {
    return jdbc.update("UPDATE agent_helpers SET sealed_details = ?, row_version = ? WHERE id = ? AND row_version = ?",
      values(sealed, version, helper.id(), helper.version())) == 1;
  }

  // ---- start codes and sessions --------------------------------------------------------------------------------------

  List<Session> sessions(UUID owner) {
    return jdbc.query(SESSIONS + " WHERE owner_id = ? ORDER BY helper_id", values(owner), SESSION);
  }

  Optional<Session> session(UUID owner, UUID helper) {
    return jdbc.query(SESSIONS + " WHERE owner_id = ? AND helper_id = ?", values(owner, helper), SESSION).stream()
      .findFirst();
  }

  Optional<Session> byDigest(byte[] digest) {
    return jdbc.query(SESSIONS + " WHERE digest = ?", values((Object) digest), SESSION).stream().findFirst();
  }

  /** Puts this code or session in the place of whatever the helper had. */
  void replace(Session session) {
    jdbc.update("DELETE FROM agent_helper_sessions WHERE helper_id = ?", values(session.helper()));
    jdbc.update(
      "INSERT INTO agent_helper_sessions (helper_id, owner_id, kind, digest, sealed_details, row_version, started_at, "
        + "expires_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
      values(session.helper(), session.owner(), session.kind().name(), session.digest(), session.sealed(),
        session.version(), at(session.startedAt()), at(session.expiresAt()), at(session.lastSeenAt())));
  }

  void seen(Session session, Instant now) {
    jdbc.update("UPDATE agent_helper_sessions SET last_seen_at = ? WHERE digest = ?",
      values(at(now), session.digest()));
  }

  boolean delete(Session session) {
    return jdbc.update("DELETE FROM agent_helper_sessions WHERE digest = ?", values((Object) session.digest())) == 1;
  }

  List<Session> expiredSessions(Instant now, int limit) {
    return jdbc.query(SESSIONS + " WHERE expires_at <= ? ORDER BY expires_at FETCH FIRST ? ROWS ONLY",
      values(at(now), limit), SESSION);
  }

  // ---- tasks ---------------------------------------------------------------------------------------------------------

  List<Task> tasks(UUID owner) {
    return jdbc.query(TASKS + " WHERE owner_id = ? ORDER BY reported_at, id", values(owner), TASK);
  }

  Optional<Task> task(UUID owner, UUID id) {
    return jdbc.query(TASKS + " WHERE owner_id = ? AND id = ?", values(owner, id), TASK).stream().findFirst();
  }

  void insert(Task task) {
    jdbc.update(
      "INSERT INTO agent_tasks (id, owner_id, helper_id, state, sealed_details, row_version, reported_at, allowed_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
      values(task.id(), task.owner(), task.helper(), task.state().name(), task.sealed(), task.version(),
        at(task.reportedAt()), at(task.allowedAt())));
  }

  /** Replaces exactly the version the caller read. */
  boolean update(Task task, long from) {
    return jdbc.update(
      "UPDATE agent_tasks SET state = ?, sealed_details = ?, row_version = ?, reported_at = ?, allowed_at = ? "
        + "WHERE id = ? AND row_version = ?",
      values(task.state().name(), task.sealed(), task.version(), at(task.reportedAt()), at(task.allowedAt()), task.id(),
        from)) == 1;
  }

  boolean delete(Task task) {
    return jdbc.update("DELETE FROM agent_tasks WHERE id = ?", values(task.id())) == 1;
  }

  // ---- "May ask to run tasks" ----------------------------------------------------------------------------------------

  /** Only for connections that are live, so an ended one never counts, whether its row is gone yet or not. */
  List<Ask> asks(UUID owner, Instant now) {
    return jdbc.query(
      ASKS + " JOIN agent_connections c ON c.id = a.connection_id AND c.owner_id = a.owner_id WHERE a.owner_id = ? "
        + "AND a.expires_at > ? AND c.ended_at IS NULL AND c.expires_at > ? ORDER BY a.allowed_at",
      values(owner, at(now), at(now)), ASK);
  }

  List<Ask> everyAsk(UUID owner) {
    return jdbc.query(ASKS + " WHERE a.owner_id = ?", values(owner), ASK);
  }

  void replace(Ask ask) {
    deleteAsk(ask.owner(), ask.connection());
    jdbc.update(
      "INSERT INTO agent_ask_permissions (connection_id, owner_id, sealed_details, row_version, allowed_at, expires_at) "
        + "VALUES (?, ?, ?, ?, ?, ?)",
      values(ask.connection(), ask.owner(), ask.sealed(), ask.version(), at(ask.allowedAt()), at(ask.expiresAt())));
  }

  boolean deleteAsk(UUID owner, UUID connection) {
    return jdbc.update("DELETE FROM agent_ask_permissions WHERE owner_id = ? AND connection_id = ?",
      values(owner, connection)) == 1;
  }

  int deleteAsks(UUID owner) {
    return jdbc.update("DELETE FROM agent_ask_permissions WHERE owner_id = ?", values(owner));
  }

  /** Permissions that are over, or whose connection is. */
  int deleteOverAsks(Instant now) {
    return jdbc.update("DELETE FROM agent_ask_permissions WHERE expires_at <= ? OR connection_id IN "
      + "(SELECT id FROM agent_connections WHERE ended_at IS NOT NULL)", values(at(now)));
  }

  /** The permission of this connection, if it counts now. */
  Optional<Ask> ask(UUID owner, UUID connection, Instant now) {
    return asks(owner, now).stream().filter(one -> one.connection().equals(connection)).findFirst();
  }

  // ---- runs ----------------------------------------------------------------------------------------------------------

  Optional<Run> run(UUID owner, UUID id) {
    return jdbc.query(RUNS + " WHERE owner_id = ? AND id = ?", values(owner, id), RUN).stream().findFirst();
  }

  List<Run> openRuns(UUID owner) {
    return jdbc.query(RUNS + " WHERE owner_id = ? AND ended_at IS NULL ORDER BY asked_at, id", values(owner), RUN);
  }

  List<Run> endedRuns(UUID owner, int limit) {
    return jdbc.query(
      RUNS + " WHERE owner_id = ? AND ended_at IS NOT NULL ORDER BY asked_at DESC, id FETCH FIRST ? ROWS ONLY",
      values(owner, limit), RUN);
  }

  List<Run> runs(UUID owner) {
    return jdbc.query(RUNS + " WHERE owner_id = ?", values(owner), RUN);
  }

  /** The run of this task that the owner approved last, other than {@code except}. */
  Optional<Run> lastApproved(UUID owner, UUID task, UUID except) {
    return jdbc.query(RUNS
      + " WHERE owner_id = ? AND task_id = ? AND id <> ? AND approved_at IS NOT NULL ORDER BY approved_at DESC, id "
      + "FETCH FIRST 1 ROWS ONLY", values(owner, task, except), RUN).stream().findFirst();
  }

  int asked(UUID owner, UUID connection, Instant after) {
    return jdbc.query("SELECT COUNT(*) FROM agent_runs WHERE owner_id = ? AND connection_id = ? AND asked_at > ?",
      values(owner, connection, at(after)), (row, index) -> row.getInt(1)).getFirst();
  }

  /**
   * How many of this connection's latest requests the owner turned down or let run out, counting back from now to the last
   * one they approved, and at most {@code limit}. A withdrawn one is passed over.
   */
  int refusedInARow(UUID owner, UUID connection, Instant since, int limit) {
    int refused = 0;
    for (boolean approved : jdbc.query(
      "SELECT approved_at FROM agent_runs WHERE owner_id = ? AND connection_id = ? AND asked_at >= ? AND "
        + "(approved_at IS NOT NULL OR state IN ('DECLINED', 'EXPIRED')) ORDER BY asked_at DESC, id FETCH FIRST ? ROWS "
        + "ONLY",
      values(owner, connection, at(since), limit), (row, index) -> row.getObject(1, OffsetDateTime.class) != null)) {
      if (approved)
        break;
      refused++;
    }
    return refused;
  }

  void insert(Run run) {
    jdbc.update(
      "INSERT INTO agent_runs (id, owner_id, connection_id, helper_id, task_id, state, sealed_details, row_version, "
        + "asked_at, ends_at, approved_at, released_at, ended_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      values(run.id(), run.owner(), run.connection(), run.helper(), run.task(), run.state().name(), run.sealed(),
        run.version(), at(run.askedAt()), at(run.endsAt()), at(run.approvedAt()), at(run.releasedAt()),
        at(run.endedAt())));
  }

  /** Replaces exactly the version the caller read. */
  boolean update(Run run, long from) {
    return jdbc.update(
      "UPDATE agent_runs SET state = ?, sealed_details = ?, row_version = ?, ends_at = ?, approved_at = ?, "
        + "released_at = ?, ended_at = ? WHERE id = ? AND row_version = ?",
      values(run.state().name(), run.sealed(), run.version(), at(run.endsAt()), at(run.approvedAt()),
        at(run.releasedAt()), at(run.endedAt()), run.id(), from)) == 1;
  }

  boolean delete(Run run) {
    return jdbc.update("DELETE FROM agent_runs WHERE id = ?", values(run.id())) == 1;
  }

  List<UUID> ownersWithOpenRuns() {
    return jdbc.query("SELECT DISTINCT owner_id FROM agent_runs WHERE ended_at IS NULL", values(),
      (row, index) -> row.getObject(1, UUID.class));
  }

  int deleteOpenRuns(UUID owner) {
    return jdbc.update("DELETE FROM agent_runs WHERE owner_id = ? AND ended_at IS NULL", values(owner));
  }

  int deleteRunsEndedBefore(Instant limit) {
    return jdbc.update("DELETE FROM agent_runs WHERE ended_at < ?", values(at(limit)));
  }

  // ---- everything ----------------------------------------------------------------------------------------------------

  /** Ends all of it for every owner and keeps only the helpers' names. */
  int deleteAllAuthority() {
    return jdbc.update("DELETE FROM agent_helper_sessions") + jdbc.update("DELETE FROM agent_tasks")
      + jdbc.update("DELETE FROM agent_ask_permissions");
  }

  List<Helper> everyHelper() {
    return jdbc.query(HELPERS, HELPER);
  }

  List<Task> everyTask() {
    return jdbc.query(TASKS, TASK);
  }

  List<Session> everySession() {
    return jdbc.query(SESSIONS, SESSION);
  }

  List<Ask> everyAsk() {
    return jdbc.query(ASKS, ASK);
  }

  private static PreparedStatementSetter values(Object... values) {
    return statement -> {
      for (int i = 0; i < values.length; i++)
        switch (values[i]) {
          // Only times may be missing here.
          case null -> statement.setNull(i + 1, Types.TIMESTAMP_WITH_TIMEZONE);
          case byte[] bytes -> statement.setBytes(i + 1, bytes);
          case Object value -> statement.setObject(i + 1, value);
        }
    };
  }

  private static OffsetDateTime at(Instant instant) {
    return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
