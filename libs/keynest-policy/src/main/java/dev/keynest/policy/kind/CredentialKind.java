package dev.keynest.policy.kind;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * The kind of secret a Vault item holds (ADR-0031 §1). Every kind except {@link #LOGIN} has a built-in policy document
 * whose ID starts with {@link #RESERVED_PREFIX}; a login uses the account's or a website's rules instead.
 */
public enum CredentialKind {

  /** A website or service password, checked against the account's or the website's rules. */
  LOGIN("login", null, true),
  /** A passphrase for a backup, an encrypted disk or an export. */
  BACKUP_PASSPHRASE("backup-passphrase", "keynest.kind.backup-passphrase.v1", true),
  /** A token or key a vendor issued. */
  API_TOKEN("api-token", "keynest.kind.api-token.v1", false),
  /** A website's TOTP seed, as a base32 key or an {@code otpauth://totp/} link. */
  AUTHENTICATOR_KEY("authenticator-key", "keynest.kind.authenticator-key.v1", false),
  /** A website's single-use recovery codes, one per line. */
  RECOVERY_CODES("recovery-codes", "keynest.kind.recovery-codes.v1", false);

  /** Policy IDs under this prefix belong to the kinds; no account policy, website rule or login may use one. */
  public static final String RESERVED_PREFIX = "keynest.kind.";

  private final String wireValue;
  private final String policyId;
  private final boolean generated;

  CredentialKind(String wireValue, String policyId, boolean generated) {
    this.wireValue = wireValue;
    this.policyId = policyId;
    this.generated = generated;
  }

  /** The kind's name in JSON and in the database, such as {@code api-token}. */
  public String wireValue() {
    return wireValue;
  }

  /** The kind's built-in policy ID, or empty for {@link #LOGIN}. */
  public Optional<String> policyId() {
    return Optional.ofNullable(policyId);
  }

  /** Whether Keynest generates secrets of this kind; tokens, keys and codes come from their issuer. */
  public boolean generated() {
    return generated;
  }

  /**
   * The kind with this wire value.
   *
   * @throws IllegalArgumentException for an unknown value
   */
  public static CredentialKind fromWire(String value) {
    Objects.requireNonNull(value, "value");
    for (CredentialKind kind : values()) {
      if (kind.wireValue.equals(value)) {
        return kind;
      }
    }
    throw new IllegalArgumentException("unknown credential kind");
  }

  /** Whether a policy ID lies in the kinds' reserved namespace, compared without regard to case. */
  public static boolean isReservedPolicyId(String policyId) {
    return policyId != null && policyId.toLowerCase(Locale.ROOT).startsWith(RESERVED_PREFIX);
  }

  /**
   * Whether a stored kind and policy ID agree (ADR-0031 §2): a login never carries a reserved policy ID, and every other
   * kind carries exactly its own.
   */
  public boolean agreesWith(String storedPolicyId) {
    if (storedPolicyId == null) {
      return false;
    }
    return this == LOGIN ? !isReservedPolicyId(storedPolicyId) : policyId.equals(storedPolicyId);
  }
}
