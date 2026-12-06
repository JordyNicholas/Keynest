package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "keynest.vault")
public class VaultKeyProperties {

  public static final String DEMO_KEY_HEX = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /** 32-byte AES key as hex (64 hex chars). */
  private String keyHex = DEMO_KEY_HEX;
  private String keyId = "vault-v1";
  private boolean allowDemoKey;
  /**
   * Seal format for new vault writes (ADR-0024). {@code v1} stays the default until the rollout evidence exists; reads
   * accept both formats either way.
   */
  private SealWriteFormat sealFormat = SealWriteFormat.V1;

  /** Formats Manager can write. */
  public enum SealWriteFormat {
    V1, V2
  }

  public String getKeyHex() {
    return keyHex;
  }

  public void setKeyHex(String keyHex) {
    this.keyHex = keyHex;
  }

  public String getKeyId() {
    return keyId;
  }

  public void setKeyId(String keyId) {
    this.keyId = keyId;
  }

  public SealWriteFormat getSealFormat() {
    return sealFormat;
  }

  public void setSealFormat(SealWriteFormat sealFormat) {
    this.sealFormat = sealFormat;
  }

  public boolean isAllowDemoKey() {
    return allowDemoKey;
  }

  public void setAllowDemoKey(boolean allowDemoKey) {
    this.allowDemoKey = allowDemoKey;
  }
}
