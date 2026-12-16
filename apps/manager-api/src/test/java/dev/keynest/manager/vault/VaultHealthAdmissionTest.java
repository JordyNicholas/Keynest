package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

/** ADR-0028 §3: one check per owner and two per instance; a refused request takes no slot and leaves nothing held. */
class VaultHealthAdmissionTest {

  @Test
  void oneCheckPerOwnerAndTwoPerInstance() {
    var admission = new VaultHealthAdmission();
    UUID first = UUID.randomUUID(), second = UUID.randomUUID(), third = UUID.randomUUID();
    var a = admission.acquire(first);
    assertThatThrownBy(() -> admission.acquire(first)).isInstanceOf(VaultHealthAdmission.Busy.class);
    var b = admission.acquire(second);
    assertThatThrownBy(() -> admission.acquire(third)).isInstanceOf(VaultHealthAdmission.Busy.class);
    // The instance refusal did not leave the third owner marked as running.
    a.close();
    var c = admission.acquire(third);
    assertThatThrownBy(() -> admission.acquire(first)).isInstanceOf(VaultHealthAdmission.Busy.class);
    b.close();
    c.close();
    c.close();
    try (var again = admission.acquire(first); var other = admission.acquire(second)) {
      assertThat(again).isNotNull();
      assertThat(other).isNotNull();
    }
  }
}
