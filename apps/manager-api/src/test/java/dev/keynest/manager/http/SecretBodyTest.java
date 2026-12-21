package dev.keynest.manager.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.tools.ToolsController;
import dev.keynest.manager.vault.VaultController;
import dev.keynest.manager.vault.VaultService;
import java.util.List;
import org.junit.jupiter.api.Test;

class SecretBodyTest {
  private static final String SECRET = "synthetic-secret-value";

  @Test
  void serializesLikeAMapAndPrintsNoValue() throws Exception {
    var body = SecretBody.of("password", SECRET, "valid", true, "codes", List.of(SECRET));
    assertThat(new ObjectMapper().writeValueAsString(body))
      .isEqualTo("{\"password\":\"" + SECRET + "\",\"valid\":true,\"codes\":[\"" + SECRET + "\"]}");
    assertThat(body.toString()).isEqualTo("SecretBody[redacted]");
    assertThat(String.valueOf(List.of(body))).doesNotContain(SECRET);
  }

  @Test
  void refusesUnpairedRepeatedOrNullEntries() {
    assertThatThrownBy(SecretBody::of).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecretBody.of("a")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecretBody.of("a", 1, "a", 2)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> SecretBody.of("a", null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void requestAndAnswerRecordsThatCarryASecretPrintNone() {
    for (Object value : List.<Object>of(
      new VaultController.CreateBody("label", null, null, SECRET, null, null, null, null, null, null, null, null),
      new VaultController.UpdateBody("label", null, null, SECRET, null, null, null, null, null, null, null),
      new VaultService.VaultItemSecretView(null, SECRET, 1L),
      new ToolsController.ValidateRequest(SECRET, null, null, null), new ToolsController.SealRequest(SECRET),
      new ToolsController.HashRequest(SECRET), new ToolsController.VerifyRequest(SECRET, SECRET)))
      assertThat(value.toString()).as(value.getClass().getSimpleName()).doesNotContain(SECRET).endsWith("[redacted]");
  }
}
