package dev.keynest.manager.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The small parts under agent runs' setup that every other check rests on (ADR-0047 §2, §4 and §5). */
class HelperPartsTest {
  private static final TaskEntry ENTRY = new TaskEntry("deploy", "/bin/a", List.of("b", "c"), "/d", List.of("E", "F"),
    List.of("g"), 5);

  /** Parts that only differ in where one ends and the next begins are different content. */
  @Test
  void twoDifferentThingsNeverHaveTheSameDigest() {
    var digests = Stream.of(new StepContent("a").with("bc"), new StepContent("ab").with("c"),
      new StepContent("a").with("b").with("c"), new StepContent("a").with("bc").with(""), new StepContent("abc"))
      .map(StepContent::digest).toList();
    assertThat(digests).doesNotHaveDuplicates().allMatch(digest -> digest.matches("[0-9a-f]{64}"));
    assertThat(new StepContent("a").with("bc").digest()).isEqualTo(digests.getFirst());
  }

  @Test
  void aRowsSealIsBoundToEveryPartOfIt() {
    UUID one = new UUID(1, 2);
    UUID two = new UUID(3, 4);
    byte[] bound = {1, 2};
    var aads = Stream
      .of(HelperSeals.aad(HelperSeals.Kind.TASK, one, two, 1, bound),
        HelperSeals.aad(HelperSeals.Kind.ASK, one, two, 1, bound),
        HelperSeals.aad(HelperSeals.Kind.TASK, two, one, 1, bound),
        HelperSeals.aad(HelperSeals.Kind.TASK, one, two, 2, bound),
        HelperSeals.aad(HelperSeals.Kind.TASK, one, two, 1, new byte[]{1, 3}))
      .map(aad -> java.util.HexFormat.of().formatHex(aad)).toList();
    assertThat(aads).doesNotHaveDuplicates();
    assertThat(HelperRows.Task.bound(one, HelperRows.TaskState.NEW))
      .isNotEqualTo(HelperRows.Task.bound(one, HelperRows.TaskState.ALLOWED))
      .isNotEqualTo(HelperRows.Task.bound(two, HelperRows.TaskState.NEW));
    Instant now = Instant.ofEpochSecond(1_800_000_000L);
    byte[] digest = new byte[32];
    assertThat(HelperRows.Session.bound(HelperRows.SessionKind.CODE, digest, now, now.plusSeconds(1)))
      .isNotEqualTo(HelperRows.Session.bound(HelperRows.SessionKind.SESSION, digest, now, now.plusSeconds(1)))
      .isNotEqualTo(HelperRows.Session.bound(HelperRows.SessionKind.CODE, digest, now, now.plusSeconds(2)));
    assertThatThrownBy(() -> HelperSeals.aad(HelperSeals.Kind.TASK, one, two, 0, bound))
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aTasksDetailsComeBackAsTheyWereAndNothingElseIsRead() {
    Map<String, UUID> logins = Map.of("E", new UUID(1, 2), "F", new UUID(3, 4));
    for (var details : List.of(new TaskDetails(ENTRY, Map.of()), new TaskDetails(ENTRY, logins)))
      assertThat(TaskDetails.fromBytes(details.toBytes())).isEqualTo(details);
    for (String bad : List.of("", "{}", "{\"entry\":{}}", "[]"))
      assertThatThrownBy(() -> TaskDetails.fromBytes(bad.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class).hasNoCause();
    Map<String, UUID> missing = new HashMap<>(logins);
    missing.put("F", null);
    Map<String, UUID> shared = Map.of("E", new UUID(1, 2), "F", new UUID(1, 2));
    for (var wrong : List.of(missing, shared, Map.of("E", new UUID(1, 2))))
      assertThatThrownBy(() -> new TaskDetails(ENTRY, wrong)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nothingHerePrintsWhatItHolds() {
    Instant now = Instant.now();
    UUID id = UUID.randomUUID();
    var details = new TaskDetails(ENTRY, Map.of());
    for (Object holder : List.of(ENTRY, details, new Helpers.StartCode(id, "canary", "canary", now),
      new Helpers.Started("canary", "canary", now),
      new HelperTasks.Listed(id, id, "NEW", 1, ENTRY, Map.of(), now, null)))
      assertThat(holder.toString()).doesNotContain("canary", "deploy", "/bin/a");
  }
}
