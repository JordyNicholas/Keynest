package dev.keynest.manager.security;

import dev.keynest.manager.security.SecurityEventLogger.Action;
import dev.keynest.manager.security.SecurityEventLogger.Outcome;
import dev.keynest.manager.ai.AiFailure;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** ADR-0027 §7: a row holds the log line's fixed fields and only the extra fields its action allows. */
class SecurityEventTest {
  private static final UUID ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
  private static final Pattern EVENT = Pattern.compile("event_id=(\\S+) occurred_at=(\\S+)");

  private enum Kind {
    OLDER, MISSING
  }

  @Test
  void extraFieldsAreCheckedAgainstAFixedList() {
    Instant now = Instant.now();
    assertThatThrownBy(() -> SecurityEvent.job(ID, now, Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, ID,
      "user@example.test", Map.of())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.job(ID, now, Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, null, "older", Map.of()))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.job(ID, now, Action.KEYRING_ROTATION_SCHEDULED, Outcome.SUCCESS, ID, null, Map.of()))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.job(ID, now, Action.VAULT_ANCHOR_COMPACTION, Outcome.SUCCESS, null, null, Map.of("path", 1L)))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.job(ID, now, Action.VAULT_ANCHOR_REANCHOR, Outcome.SUCCESS, null, null, Map.of("users", -1L)))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecurityEvent.job(ID, now, Action.KEYRING_ROTATION_SCHEDULED, Outcome.SUCCESS, null, null,
      Map.of("users", 1L))).isInstanceOf(IllegalArgumentException.class);
    // Background jobs have no account and no HTTP status; requests always have a status.
    assertThatThrownBy(() -> new SecurityEvent(ID, now, Action.VAULT_ANCHOR_COMPACTION, Outcome.SUCCESS, 0, ID, null,
      null, Map.of(), null, null, null, null, null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecurityEvent.request(ID, now, Action.AUTH_LOGIN, Outcome.OTHER, 0, null))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.request(ID, now, Action.KEYRING_ROTATION_SCHEDULED, Outcome.OTHER, 200, null))
      .isInstanceOf(IllegalArgumentException.class);
  }

  /** ADR-0047 §8: Keynest itself can end a helper's session, and letting an agent ask names its connection. */
  @Test
  void anAgentRunsSetupEventsNameTheirOwnerAndOnlyAskingNamesAConnection() {
    Instant now = Instant.now();
    for (Action action : List.of(Action.AGENT_HELPER_START, Action.AGENT_TASK_ALLOW)) {
      assertThat(SecurityEvent.agent(ID, now, action, Outcome.SUCCESS, 200, ID, null, null).accountId()).isEqualTo(ID);
      assertThatThrownBy(() -> SecurityEvent.agent(ID, now, action, Outcome.SUCCESS, 0, ID, null, null))
        .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> SecurityEvent.agent(ID, now, action, Outcome.SUCCESS, 200, ID, ID, null))
        .isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(SecurityEvent.agent(ID, now, Action.AGENT_HELPER_END, Outcome.SUCCESS, 0, ID, null, null).httpStatus())
      .isZero();
    assertThatThrownBy(
      () -> SecurityEvent.agent(ID, now, Action.AGENT_HELPER_END, Outcome.SUCCESS, 0, null, null, null))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecurityEvent.agent(ID, now, Action.AGENT_END, Outcome.SUCCESS, 0, ID, null, null))
      .isInstanceOf(IllegalArgumentException.class);
    assertThat(SecurityEvent.agent(ID, now, Action.AGENT_ASK_ALLOW, Outcome.SUCCESS, 200, ID, ID, null).accountId())
      .isEqualTo(ID);
    assertThatThrownBy(() -> new SecurityEventLogger(null).recordAgentRunStep(Action.AGENT_TASK_ALLOW, 200, ID, null))
      .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void onlyAStepOfAnAgentRunNamesTheRunWithItsOwnerAndConnection() {
    Instant now = Instant.now();
    for (Action action : List.of(Action.AGENT_RUN_REQUEST, Action.AGENT_RUN_APPROVE, Action.AGENT_RUN_DECLINE,
      Action.AGENT_RUN_RELEASE, Action.AGENT_RUN_END)) {
      assertThat(SecurityEvent.agentRun(ID, now, action, 200, ID, ID, ID).agentRun()).isEqualTo(ID);
      assertThatThrownBy(() -> SecurityEvent.agentRun(ID, now, action, 200, ID, null, ID))
        .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> SecurityEvent.agentRun(ID, now, action, 200, null, ID, ID))
        .isInstanceOf(IllegalArgumentException.class);
    }
    // Keynest itself ends a run it lost sight of, and nothing else of one.
    assertThat(SecurityEvent.agentRun(ID, now, Action.AGENT_RUN_END, 0, ID, ID, ID).httpStatus()).isZero();
    assertThatThrownBy(() -> SecurityEvent.agentRun(ID, now, Action.AGENT_RUN_RELEASE, 0, ID, ID, ID))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecurityEvent.agentRun(ID, now, Action.AGENT_ASK_ALLOW, 200, ID, ID, ID))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new SecurityEventLogger(null).recordAgentRun(Action.AGENT_RUN_RELEASE, 200, ID, ID, ID))
      .isInstanceOf(IllegalStateException.class);
  }

  /** ADR-0039 follow-up: only the two AI actions carry a result, and only one from the fixed list. */
  @Test
  void theFixedResultsAreTheSuggestionReasonsAndEveryAiFailureCodeAndTheDatabaseAllowsTheSame() throws IOException {
    Set<String> expected = Stream.concat(Stream.of("FOUND", "NO_RULES", "UNREADABLE", "NOT_USABLE"),
      Arrays.stream(AiFailure.Code.values()).map(Enum::name)).collect(Collectors.toSet());
    assertThat(SecurityEvent.AI_RESULTS).isEqualTo(expected);
    String migration;
    try (InputStream in = getClass().getResourceAsStream("/db/migration/V33__saved_ai_keys.sql")) {
      migration = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    Matcher check = Pattern.compile("result IN \\(([^)]*)\\)").matcher(migration);
    assertThat(check.find()).isTrue();
    assertThat(Arrays.stream(check.group(1).split(",")).map(v -> v.trim().replace("'", "")).collect(Collectors.toSet()))
      .isEqualTo(expected);
  }

  @Test
  void onlyAiActionsCarryAFixedResult() {
    Instant now = Instant.now();
    assertThat(SecurityEvent.request(ID, now, Action.AI_RULES_SUGGEST, Outcome.SUCCESS, 200, null, "NO_RULES").result())
      .isEqualTo("NO_RULES");
    assertThat(
      SecurityEvent.request(ID, now, Action.AI_POLICY_EXPLAIN, Outcome.ERROR, 502, null, "AI_UNAVAILABLE").result())
      .isEqualTo("AI_UNAVAILABLE");
    assertThat(SecurityEvent.request(ID, now, Action.AI_BREACH_READ, Outcome.SUCCESS, 200, null, "NOT_USABLE").result())
      .isEqualTo("NOT_USABLE");
    assertThatThrownBy(() -> SecurityEvent.request(ID, now, Action.VAULT_LIST, Outcome.SUCCESS, 200, null, "FOUND"))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> SecurityEvent.request(ID, now, Action.AI_RULES_SUGGEST, Outcome.SUCCESS, 200, null, "minlength: 8;"))
      .isInstanceOf(IllegalArgumentException.class);
  }

  /** Every AI action but those about saved keys, so that a new one can't be left out of one of the lists again. */
  @Test
  void everyActionThatAsksAProviderStoresItsResultAndTheCallsNumbers() {
    var asks = java.util.Arrays.stream(Action.values())
      .filter(action -> action.name().startsWith("AI_") && !action.name().startsWith("AI_KEY_")).toList();
    assertThat(asks).contains(Action.AI_RULES_ERROR_READ).allMatch(SecurityEvent::asksProvider);
    assertThat(java.util.Arrays.stream(Action.values()).filter(SecurityEvent::asksProvider)).hasSameSizeAs(asks);
    for (Action action : asks) {
      var store = mock(SecurityEventStore.class);
      new SecurityEventLogger(store).record(action, 200, null, "FOUND",
        Map.of("provider_status", 200L, "attempts", 2L));
      var row = org.mockito.ArgumentCaptor.forClass(SecurityEvent.class);
      org.mockito.Mockito.verify(store).offer(row.capture());
      assertThat(row.getValue().counts()).as(action.name()).containsEntry("provider_status", 200L)
        .containsEntry("attempts", 2L);
      assertThat(row.getValue().result()).isEqualTo("FOUND");
    }
  }

  @Test
  void theRowHasTheLogLinesEventIdAndTime() {
    var store = mock(SecurityEventStore.class);
    var events = new SecurityEventLogger(store);
    var capture = capture();
    try {
      UUID owner = UUID.randomUUID();
      events.record(Action.VAULT_REVEAL, 200, owner);
      var row = ArgumentCaptor.forClass(SecurityEvent.class);
      verify(store).offer(row.capture());
      Matcher line = EVENT.matcher(capture.messages().getFirst());
      assertThat(line.find()).isTrue();
      assertThat(row.getValue().eventId()).hasToString(line.group(1));
      assertThat(row.getValue().occurredAt()).hasToString(line.group(2));
      assertThat(row.getValue().accountId()).isEqualTo(owner);
      assertThat(capture.messages().getFirst()).doesNotContain(owner.toString());
    } finally {
      release(capture);
    }
  }

  @Test
  void reanchorAndCompactionCountsReachTheRowInTheLogLinesOrder() {
    var store = mock(SecurityEventStore.class);
    var events = new SecurityEventLogger(store);
    Map<Kind, Long> kinds = new EnumMap<>(Kind.class);
    kinds.put(Kind.OLDER, 2L);
    kinds.put(Kind.MISSING, 0L);
    events.recordAnchorReanchor(3, 4, kinds, 1, 0);
    events.recordAnchorCompaction(Outcome.REJECTED, 0, 0, 0, 0);
    var rows = ArgumentCaptor.forClass(SecurityEvent.class);
    verify(store, org.mockito.Mockito.times(2)).offer(rows.capture());
    assertThat(rows.getAllValues().get(0).countsText())
      .isEqualTo("users=3 items=4 users_without_log=1 unverifiable_logs=0 older=2 missing=0");
    assertThat(rows.getAllValues().get(1).countsText()).isEqualTo("compacted=0 below_threshold=0 busy=0 failed=0");
    assertThat(rows.getAllValues().get(1).outcome()).isEqualTo(Outcome.REJECTED);
  }

  /** ADR-0039 §7: an AI request's provider call, as two fixed numbers in the log line and the row's counts. */
  @Test
  void anAiProviderCallReachesTheLogLineAndTheRowAsFixedNumbers() {
    var store = mock(SecurityEventStore.class);
    var events = new SecurityEventLogger(store);
    var capture = capture();
    try {
      events.record(Action.AI_RULES_SUGGEST, 502, null, "AI_UNAVAILABLE",
        Map.of("provider_status", 503L, "attempts", 2L));
      events.record(Action.AI_POLICY_EXPLAIN, 502, null, "AI_UNAVAILABLE",
        Map.of("provider_status", 0L, "attempts", 2L));
      var rows = ArgumentCaptor.forClass(SecurityEvent.class);
      verify(store, org.mockito.Mockito.times(2)).offer(rows.capture());
      assertThat(capture.messages().get(0))
        .endsWith("http_status=502 result=AI_UNAVAILABLE provider_status=503 attempts=2");
      assertThat(capture.messages().get(1)).endsWith("result=AI_UNAVAILABLE provider_status=0 attempts=2");
      assertThat(rows.getAllValues().get(0).countsText()).isEqualTo("provider_status=503 attempts=2");
    } finally {
      release(capture);
    }
  }

  @Test
  void anAiCallOutsideItsFixedRangesOrOnAnotherActionIsDropped() {
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 200L, "attempts", 1L))).hasSize(2);
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 700L, "attempts", 1L))).isEmpty();
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 50L, "attempts", 1L))).isEmpty();
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 503L, "attempts", 3L))).isEmpty();
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 503, "attempts", 2))).isEmpty();
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 503L))).isEmpty();
    assertThat(SecurityEvent.aiCall(Map.of("provider_status", 503L, "text", 2L))).isEmpty();
    assertThat(SecurityEvent.aiCall(null)).isEmpty();
    var store = mock(SecurityEventStore.class);
    var capture = capture();
    try {
      new SecurityEventLogger(store).record(Action.VAULT_REVEAL, 200, null, null,
        Map.of("provider_status", 503L, "attempts", 2L));
      assertThat(capture.messages().getFirst()).doesNotContain("provider_status");
    } finally {
      release(capture);
    }
  }

  @Test
  void aRowThatFailsTheChecksIsDroppedButTheLogLineIsWritten() {
    var store = mock(SecurityEventStore.class);
    var events = new SecurityEventLogger(store);
    var capture = capture();
    try {
      events.recordAnchorMismatch(ID, "label-secret-sentinel");
      verify(store, never()).offer(org.mockito.ArgumentMatchers.any());
      verify(store).dropInvalid();
      assertThat(capture.messages()).hasSize(1);
    } finally {
      release(capture);
    }
  }

  @Test
  void withoutAStoreOnlyTheLogLineIsWritten() {
    var capture = capture();
    try {
      new SecurityEventLogger().recordJob(Action.KEYRING_ROTATION_SCHEDULED, Outcome.SUCCESS);
      assertThat(capture.messages()).hasSize(1);
    } finally {
      release(capture);
    }
  }

  private static LogCapture capture() {
    return LogCapture.of(SecurityEventLogger.class);
  }

  private static void release(LogCapture capture) {
    capture.close();
  }
}
