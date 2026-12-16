package dev.keynest.manager.auth.secondfactor;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RecoveryCodesTest {
  @Test
  void generatesTenDistinctGroupedCodesFromTheAlphabet() {
    List<String> codes = RecoveryCodes.generate(new SecureRandom());
    assertThat(codes).hasSize(RecoveryCodes.COUNT);
    assertThat(new HashSet<>(codes)).hasSize(RecoveryCodes.COUNT);
    for (String code : codes) {
      assertThat(code).matches("[A-HJ-NP-Z2-9]{4}(-[A-HJ-NP-Z2-9]{4}){3}");
      assertThat(RecoveryCodes.normalize(code)).hasValue(code.replace("-", ""));
    }
  }

  @Test
  void normalizesWhatPeopleTypeAndRefusesTheRest() {
    assertThat(RecoveryCodes.normalize(" abcd-efgh jkmn-pqrs ")).hasValue("ABCDEFGHJKMNPQRS");
    assertThat(RecoveryCodes.normalize("ABCDEFGHJKMNPQR")).isEmpty();
    assertThat(RecoveryCodes.normalize("ABCDEFGHJKMNPQRS2")).isEmpty();
    assertThat(RecoveryCodes.normalize("ABCDEFGHJKMNPQR0")).isEmpty();
    assertThat(RecoveryCodes.normalize("ABCDEFGHJKMNPQR!")).isEmpty();
    assertThat(RecoveryCodes.normalize(null)).isEmpty();
    assertThat(RecoveryCodes.normalize("A".repeat(65))).isEmpty();
  }

  @Test
  void digestsAreStableAndDistinct() {
    assertThat(RecoveryCodes.digest("ABCDEFGHJKMNPQRS")).hasSize(32).isEqualTo(RecoveryCodes.digest("ABCDEFGHJKMNPQRS"))
      .isNotEqualTo(RecoveryCodes.digest("ABCDEFGHJKMNPQRT"));
  }
}
