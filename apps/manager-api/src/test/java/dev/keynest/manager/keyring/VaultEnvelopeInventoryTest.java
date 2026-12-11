package dev.keynest.manager.keyring;

import dev.keynest.seal.KeynestSeal;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** How startup classifies stored envelopes and wrapped keys (ADR-0026 §2); anything unreadable is never a data key. */
class VaultEnvelopeInventoryTest {

  private static final KeynestSeal SEAL = new KeynestSeal();
  private static final String DATA_KEY_ID = "dk:" + "ab".repeat(16);
  private static final String MASTER_KEY_ID = "mk:" + "cd".repeat(16);

  @Test
  void onlyASealV2EnvelopeNamingADataKeyRefersToADataKey() {
    assertThat(VaultEnvelopeInventory.refersToDataKey(v2(DATA_KEY_ID))).isTrue();
    assertThat(VaultEnvelopeInventory.refersToDataKey(v2(MASTER_KEY_ID))).isFalse();
    assertThat(VaultEnvelopeInventory.refersToDataKey(v2("vault-legacy"))).isFalse();
    assertThat(VaultEnvelopeInventory
      .refersToDataKey(SEAL.seal(bytes("item"), new byte[32], "vault-legacy", new byte[]{1}).toBytes())).isFalse();
    assertThat(VaultEnvelopeInventory.refersToDataKey(new byte[]{2, 0, 0})).isFalse();
    assertThat(VaultEnvelopeInventory.refersToDataKey(new byte[0])).isFalse();
    assertThat(VaultEnvelopeInventory.refersToDataKey(null)).isFalse();
  }

  @Test
  void aWrappedKeyNamesItsMasterKeyOrIsUnreadable() {
    assertThat(VaultEnvelopeInventory.wrappingKeyId(v2(MASTER_KEY_ID))).isEqualTo(MASTER_KEY_ID);
    assertThat(VaultEnvelopeInventory.wrappingKeyId(new byte[]{2, 7})).isEqualTo(VaultEnvelopeInventory.UNREADABLE);
    assertThat(VaultEnvelopeInventory.wrappingKeyId(new byte[]{1, 7})).isEqualTo(VaultEnvelopeInventory.UNREADABLE);
    assertThat(VaultEnvelopeInventory.wrappingKeyId(null)).isEqualTo(VaultEnvelopeInventory.UNREADABLE);
  }

  @Test
  void dataKeysAreInUseOnceAnyRowOrEnvelopeRefersToOne() {
    assertThat(new VaultEnvelopeInventory(3, 0, 3, 0).dataKeysInUse()).isFalse();
    assertThat(new VaultEnvelopeInventory(0, 0, 0, 1).dataKeysInUse()).isTrue();
    assertThat(new VaultEnvelopeInventory(1, 1, 0, 0).dataKeysInUse()).isTrue();
    assertThat(new VaultEnvelopeInventory(0, 0, 0, 2, Set.of(MASTER_KEY_ID)).wrappingKeyIds())
      .containsExactly(MASTER_KEY_ID);
  }

  private static byte[] v2(String keyId) {
    return SEAL.sealV2(bytes("item"), new byte[32], keyId, new byte[]{1}).toBytes();
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
