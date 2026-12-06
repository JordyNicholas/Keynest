package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.seal.KeynestSeal;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * ADR-0024 required evidence §2: no legacy {@code policyId} AAD written by Manager can equal a Seal v2 AAD, so a v2
 * body re-encoded as a legacy v1 row can never authenticate.
 *
 * <p>
 * Legacy rows ({@code aad_version} null) were written only before item AAD v1 (#68, 03c9a6c5). In that whole window
 * (74f40228..03c9a6c5) Manager resolved the item policy through {@code PolicyRegistry.withDefaults()}, which held only
 * the schema-validated bundled document {@code keynest.default.v1}; unknown IDs were refused. See
 * docs/operators/seal-format.md.
 */
class LegacyPolicyIdSealPrefixTest {
  private static final String V2_LABEL = "keynest-seal/";

  @Test
  void theOnlyLegacyPolicyIdDoesNotStartWithTheV2Label() {
    assertThat(PasswordPolicy.DEFAULT_POLICY_ID).isEqualTo("keynest.default.v1").doesNotStartWith(V2_LABEL);
  }

  @Test
  void noSchemaValidPolicyIdCanContainTheV2Label() throws Exception {
    Pattern id;
    try (InputStream in = PasswordPolicy.class.getResourceAsStream("/schemas/password-policy.schema.json")) {
      id = Pattern.compile(new ObjectMapper().readTree(in).at("/properties/id/pattern").asText());
    }
    assertThat(id.matcher(PasswordPolicy.DEFAULT_POLICY_ID).matches()).isTrue();
    // The pattern admits only [a-z0-9] runs joined by '.', '_' or '-': never '/', so never the v2 label.
    assertThat(id.matcher("keynest-seal/v2").matches()).isFalse();
    assertThat(id.matcher("keynest-seal").matches()).isTrue();
    assertThat(id.pattern()).doesNotContain("/");
  }

  @Test
  void everyV2AadContainsANulByteNoPolicyIdCanHold() {
    // v2 AAD = "keynest-seal/v2" (15) || header || ...; header byte 3 is flags = 0x00 in v2.0, and the extLen high
    // byte is 0x00 for suite 0x0001. A schema-valid policy ID never contains NUL, so it can never equal a v2 AAD.
    byte[] header = new KeynestSeal().sealV2(new byte[0], new byte[32], "kid", null).toBytes();
    assertThat(header[3]).isZero();
    assertThat(PasswordPolicy.DEFAULT_POLICY_ID.getBytes(StandardCharsets.UTF_8)).doesNotContain((byte) 0);
  }
}
