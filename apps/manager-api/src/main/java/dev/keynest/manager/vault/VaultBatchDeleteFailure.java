package dev.keynest.manager.vault;

/** Fixed, payload-free batch delete outcomes. Never retain item ids, input or provider/SQL causes. */
public final class VaultBatchDeleteFailure extends RuntimeException {
  public enum Code {
    DELETE_INVALID_REQUEST, DELETE_REQUEST_TOO_LARGE, DELETE_LIMIT_EXCEEDED, DELETE_SESSION_REQUIRED, DELETE_REAUTH_FAILED, DELETE_SELECTION_UNAVAILABLE, DELETE_FAILED
  }
  private final Code code;
  public VaultBatchDeleteFailure(Code code) {
    super(code.name());
    this.code = code;
  }
  public Code code() {
    return code;
  }
}
