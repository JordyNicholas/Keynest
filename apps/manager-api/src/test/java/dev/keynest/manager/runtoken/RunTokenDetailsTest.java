package dev.keynest.manager.runtoken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** ADR-0043 §3: which names and items a run token may hold, and what its seal binds. */
class RunTokenDetailsTest {
  private static final UUID ITEM = UUID.randomUUID();

  @Test
  void variableNamesAreCapitalsAndNeverChangeHowAProgramStarts() {
    for (String allowed : List.of("A", "_", "DATABASE_PASSWORD", "_X9", "A".repeat(64), "KEYNEST", "PATHS", "MY_PATH",
      "LDAP_PASSWORD", "ENVIRONMENT"))
      assertThat(RunVariableNames.allowed(allowed)).as(allowed).isTrue();
    for (String refused : List.of("", "a", "Path", "9A", "A-B", "A B", "A\n", "A=B", "É", "A".repeat(65),
      "KEYNEST_TOKEN", "KEYNEST_", "PATH", "PATHEXT", "COMSPEC", "SHELL", "IFS", "ENV", "BASH_ENV", "NODE_OPTIONS",
      "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "PERL5OPT", "PERL5LIB", "RUBYOPT", "RUBYLIB",
      "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "PYTHONPATH", "PYTHON"))
      assertThat(RunVariableNames.allowed(refused)).as(refused).isFalse();
    assertThat(RunVariableNames.allowed(null)).isFalse();
  }

  @Test
  void aTokenHoldsOneToTwentyFiveDifferentItemsAndNames() {
    List<RunTokenDetails.Variable> many = new ArrayList<>();
    for (int i = 0; i < 25; i++)
      many.add(new RunTokenDetails.Variable("V" + i, UUID.randomUUID()));
    var details = new RunTokenDetails("Website deploy", many);
    assertThat(RunTokenDetails.fromJson(details.toJson())).isEqualTo(details);
    many.add(new RunTokenDetails.Variable("ONE_MORE", UUID.randomUUID()));
    refused("Too many", many);
    refused("None", List.of());
    refused("Same name",
      List.of(new RunTokenDetails.Variable("A", ITEM), new RunTokenDetails.Variable("A", UUID.randomUUID())));
    refused("Same item", List.of(new RunTokenDetails.Variable("A", ITEM), new RunTokenDetails.Variable("B", ITEM)));
    refused("No item", List.of(new RunTokenDetails.Variable("A", null)));
    for (String name : new String[]{null, "", " padded", "x".repeat(65), "line\nbreak", "zero\u200bwidth"})
      refused(name, List.of(new RunTokenDetails.Variable("A", ITEM)));
  }

  private static void refused(String name, List<RunTokenDetails.Variable> variables) {
    assertThatThrownBy(() -> new RunTokenDetails(name, variables)).as(name)
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void unreadableDetailsAreRefusedWithoutQuotingThem() {
    for (String stored : List.of("", "not json SECRET_NAME", "{}",
      "{\"name\":\"n\",\"variables\":[{\"name\":\"PATH\"," + "\"item\":\"" + ITEM + "\"}]}",
      "{\"name\":\"n\",\"variables\":[{\"name\":\"A\",\"item\":\"x\"}]}"))
      assertThatThrownBy(() -> RunTokenDetails.fromJson(stored.getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalArgumentException.class).hasMessage("run token details not readable").hasNoCause();
  }

  @Test
  void theSealBindsEveryFieldThatDecidesWhatATokenCanDo() {
    UUID owner = UUID.randomUUID();
    UUID token = UUID.randomUUID();
    byte[] digest = new byte[32];
    Arrays.fill(digest, (byte) 7);
    byte[] aad = RunTokenSecrets.aad(owner, token, digest, Instant.ofEpochSecond(1_800_000_000L), 3);
    byte[] domain = "keynest:run-token:v1".getBytes(StandardCharsets.US_ASCII);
    assertThat(aad)
      .isEqualTo(ByteBuffer.allocate(domain.length + 80).put(domain).putLong(owner.getMostSignificantBits())
        .putLong(owner.getLeastSignificantBits()).putLong(token.getMostSignificantBits())
        .putLong(token.getLeastSignificantBits()).put(digest).putLong(1_800_000_000L).putLong(3).array());
    assertThatThrownBy(() -> RunTokenSecrets.aad(owner, token, new byte[31], Instant.EPOCH, 1))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RunTokenSecrets.aad(owner, token, digest, Instant.EPOCH, 0))
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyAWholeRunTokenHasADigest() {
    String token = RunTokens.PREFIX + "a".repeat(43);
    assertThat(RunTokens.digestOf(token)).hasValueSatisfying(digest -> assertThat(digest).hasSize(32));
    for (String other : new String[]{null, "", "a".repeat(43), token + "a", token.substring(1), token + "\n",
      token.replace("keynest", "Keynest"), RunTokens.PREFIX + "a".repeat(42) + "="})
      assertThat(RunTokens.digestOf(other)).as(other).isEmpty();
  }

  @Test
  void nothingAboutATokenShowsInItsText() {
    var variable = new RunTokenDetails.Variable("STRIPE_LIVE_KEY", ITEM);
    var details = new RunTokenDetails("Website deploy", List.of(variable));
    assertThat(variable + " " + details + " " + new RunTokens.Issued("keynest_run_x", null)).doesNotContain("STRIPE",
      "Website", ITEM.toString(), "keynest_run_");
  }
}
