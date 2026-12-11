package dev.keynest.manager.keyring;

/** The state of a master key in the keyring file (ADR-0026 §2). The codes are part of the file format. */
public enum MasterKeyState {
  /** The key the next rotation activates. Exactly one exists. */
  PENDING(1),
  /** The key that wraps new data keys. Exactly one exists. */
  ACTIVE(2),
  /** A former active key, still unwrapping data keys until a rotation's sweep finishes. */
  RETIRING(3),
  /** A key nothing refers to any more; its bytes are removed after the retention period. */
  RETIRED(4),
  /** The imported server-wide key ({@code KEYNEST_VAULT_KEY_HEX}), which keeps its existing key ID. */
  LEGACY(5);

  private final int code;

  MasterKeyState(int code) {
    this.code = code;
  }

  int code() {
    return code;
  }

  static MasterKeyState fromCode(int code) {
    for (MasterKeyState state : values())
      if (state.code == code)
        return state;
    return null;
  }
}
