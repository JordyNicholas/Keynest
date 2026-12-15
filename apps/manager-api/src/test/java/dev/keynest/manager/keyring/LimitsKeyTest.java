package dev.keynest.manager.keyring;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The limits key of the shared limits' keyed digests (ADR-0027 §3). */
class LimitsKeyTest {

  private static final byte[] ENVIRONMENT_KEY = new byte[32];

  static {
    for (int i = 0; i < ENVIRONMENT_KEY.length; i++)
      ENVIRONMENT_KEY[i] = (byte) (i + 1);
  }

  @Test
  void keyringOffDerivesFromTheEnvironmentKeyWithTheDocumentedFormat() {
    // Computed apart from this code: HKDF-SHA-256 (empty salt, info "keynest-limits/v1") of the bytes 01..20, then
    // HMAC-SHA-256 over 0x06 || "client" || "203.0.113.0/24".
    try (LimitsKey limits = LimitsKey.of(KeyringRuntime.off(new LegacyVaultKey("vault-key", ENVIRONMENT_KEY)))) {
      assertThat(HexFormat.of().formatHex(limits.digest("client", "203.0.113.0/24")))
        .isEqualTo("7c36559caf1e9b509172b364ee43583972d5512641d6aba47fa4383a15f9faa9");
    }
  }

  @Test
  void everyInstanceWithTheSameKeyringDerivesTheSameDigests() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    try (LimitsKey first = LimitsKey.fromKeyring(new KeyringHolder(keyring));
      LimitsKey second = LimitsKey.fromKeyring(new KeyringHolder(keyring))) {
      assertThat(first.digest("identity", "owner@example.invalid"))
        .isEqualTo(second.digest("identity", "owner@example.invalid"));
    }
  }

  @Test
  void theKeyringOnUsesTheActiveMasterKeyAndNotTheEnvironmentKey() {
    KeyringFile keyring = SweepFixture.keyring(0, null);
    byte[] active = keyring.active().keyCopy();
    try (LimitsKey fromKeyring = LimitsKey.fromKeyring(new KeyringHolder(keyring));
      LimitsKey fromActive = LimitsKey.fromEnvironment(new LegacyVaultKey("same-bytes", active));
      LimitsKey fromEnvironment = LimitsKey.fromEnvironment(new LegacyVaultKey("vault-key", ENVIRONMENT_KEY))) {
      byte[] digest = fromKeyring.digest("client", "203.0.113.0/24");
      assertThat(digest).isEqualTo(fromActive.digest("client", "203.0.113.0/24"))
        .isNotEqualTo(fromEnvironment.digest("client", "203.0.113.0/24"));
    }
  }

  @Test
  void aMasterKeyRotationChangesTheKeyOnceAndForAll() {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringHolder holder = new KeyringHolder(first, Duration.ofSeconds(5), 1);
    try (LimitsKey limits = LimitsKey.fromKeyring(holder)) {
      byte[] before = limits.digest("client", "203.0.113.0/24");
      KeyringFile rotated = first.rotated(new SecureRandom(), SweepFixture.NOW);
      byte[] promoted = rotated.active().keyCopy();
      holder.install(rotated, written -> {
      });

      byte[] after = limits.digest("client", "203.0.113.0/24");
      assertThat(after).isNotEqualTo(before).isEqualTo(limits.digest("client", "203.0.113.0/24"));
      try (LimitsKey fromPromoted = LimitsKey.fromEnvironment(new LegacyVaultKey("promoted", promoted))) {
        assertThat(after).isEqualTo(fromPromoted.digest("client", "203.0.113.0/24"));
      }
    }
  }

  @Test
  void purposesKeepDigestsOfTheSameValueApart() {
    try (LimitsKey limits = LimitsKey.fromEnvironment(new LegacyVaultKey("vault-key", ENVIRONMENT_KEY))) {
      assertThat(limits.digest("client", "x")).isNotEqualTo(limits.digest("identity", "x"));
      // The purpose's length is bound, so moving bytes between purpose and value changes the digest.
      assertThat(limits.digest("ab", "c")).isNotEqualTo(limits.digest("a", "bc"));
      assertThat(limits.digest("client", "x")).hasSize(32);
    }
  }

  @Test
  void refusesBadPurposesAndUseAfterClose() {
    LimitsKey limits = LimitsKey.fromEnvironment(new LegacyVaultKey("vault-key", ENVIRONMENT_KEY));
    assertThatThrownBy(() -> limits.digest("", "x")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> limits.digest("é", "x")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> limits.digest("p".repeat(65), "x")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> limits.digest(null, "x")).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> limits.digest("client", (byte[]) null)).isInstanceOf(NullPointerException.class);
    assertThatThrownBy(() -> limits.digest("client", (String) null)).isInstanceOf(NullPointerException.class);
    limits.close();
    assertThatThrownBy(() -> limits.digest("client", "x")).hasMessage("limits key closed");
  }

  @Test
  void refusesAKeyringOffRuntimeWithoutAVaultKey() {
    assertThatThrownBy(() -> LimitsKey.of(KeyringRuntime.off(null))).isInstanceOf(IllegalStateException.class)
      .hasMessage("limits key refused: the keyring is off and there is no vault key");
  }

  @Test
  void aClosedKeyringLimitsKeyRefusesToo() {
    LimitsKey limits = LimitsKey.fromKeyring(new KeyringHolder(SweepFixture.keyring(0, null)));
    limits.digest("client", "x");
    limits.close();
    assertThatThrownBy(() -> limits.digest("client", "x")).hasMessage("limits key closed");
  }

  @Test
  void digestsDuringARotationUseEitherTheOldOrTheNewKey() throws Exception {
    KeyringFile first = SweepFixture.keyring(0, null);
    KeyringHolder holder = new KeyringHolder(first, Duration.ofSeconds(5), 1);
    KeyringFile rotated = first.rotated(new SecureRandom(), SweepFixture.NOW);
    byte[] before;
    byte[] after;
    try (LimitsKey oldKey = LimitsKey.fromEnvironment(new LegacyVaultKey("old", first.active().keyCopy()));
      LimitsKey newKey = LimitsKey.fromEnvironment(new LegacyVaultKey("new", rotated.active().keyCopy()))) {
      before = oldKey.digest("client", "203.0.113.0/24");
      after = newKey.digest("client", "203.0.113.0/24");
    }
    try (LimitsKey limits = LimitsKey.fromKeyring(holder)) {
      ExecutorService pool = Executors.newFixedThreadPool(4);
      try {
        List<Future<byte[]>> results = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
          results.add(pool.submit(() -> limits.digest("client", "203.0.113.0/24")));
          if (i == 100)
            holder.install(rotated, written -> {
            });
        }
        for (Future<byte[]> result : results)
          assertThat(result.get(10, TimeUnit.SECONDS)).isIn(before, after);
      } finally {
        pool.shutdownNow();
      }
      assertThat(limits.digest("client", "203.0.113.0/24")).isEqualTo(after);
    }
  }
}
