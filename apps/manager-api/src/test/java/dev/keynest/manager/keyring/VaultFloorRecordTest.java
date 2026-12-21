package dev.keynest.manager.keyring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class VaultFloorRecordTest {

  @Test
  void everyValidRecordReadsBackAsWritten() {
    for (VaultFloorRecord record : new VaultFloorRecord[]{VaultFloorRecord.NONE,
      new VaultFloorRecord(true, false, false), new VaultFloorRecord(true, true, false),
      new VaultFloorRecord(true, false, true), new VaultFloorRecord(true, true, true)})
      assertThat(VaultFloorRecord.parse(record.text())).isEqualTo(record);
    assertThat(new VaultFloorRecord(true, true, true).text())
      .isEqualTo("keynest-vault-floors 1\nseal-floor=v2\naad-floor=v2\nlegacy-floor=refuse\n");
  }

  @Test
  void aRaisedFloorStaysRaised() {
    VaultFloorRecord seal = new VaultFloorRecord(true, false, false);
    assertThat(new VaultFloorRecord(true, true, true).with(seal)).isEqualTo(new VaultFloorRecord(true, true, true));
    assertThat(seal.with(new VaultFloorRecord(true, true, false))).isEqualTo(new VaultFloorRecord(true, true, false));
    assertThat(VaultFloorRecord.NONE.with(VaultFloorRecord.NONE)).isEqualTo(VaultFloorRecord.NONE);
  }

  @Test
  void theItemAadAndLegacyFloorsNeedTheSealFloor() {
    assertThatThrownBy(() -> new VaultFloorRecord(false, true, false)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new VaultFloorRecord(false, false, true)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void anythingElseIsRefused() {
    for (String text : new String[]{"", "keynest-vault-floors 1", "keynest-vault-floors 2\n",
      "keynest-vault-floors 1\nseal-floor=v1\n", "keynest-vault-floors 1\nseal-floor=v2\nseal-floor=v2\n",
      "keynest-vault-floors 1\naad-floor=v2\n", "keynest-vault-floors 1\nlegacy-floor=refuse\n",
      "keynest-vault-floors 1\naad-floor=v2\nseal-floor=v2\n", "keynest-vault-floors 1\r\nseal-floor=v2\r\n",
      "keynest-vault-floors 1\nseal-floor=v2\n\n", " keynest-vault-floors 1\n"})
      assertThatThrownBy(() -> VaultFloorRecord.parse(text)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("vault-floors is not a floor record this Manager wrote");
  }
}
