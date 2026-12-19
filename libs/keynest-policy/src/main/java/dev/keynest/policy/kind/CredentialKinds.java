package dev.keynest.policy.kind;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.ValidationResult;
import dev.keynest.policy.schema.PasswordPolicyDocument;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The built-in rules for each credential kind and the checks that a character policy cannot express (ADR-0031 §1): a
 * base32 authenticator key or {@code otpauth://totp/} link, and a list of recovery codes. Violation codes are fixed
 * strings; none of them carries any part of the secret.
 */
public final class CredentialKinds {

  /** An authenticator key or link longer than this is refused before it is parsed. */
  public static final int MAX_AUTHENTICATOR_INPUT = 2048;
  /** A recovery code list longer than this is refused before it is split: 50 codes of 64 characters fit. */
  public static final int MAX_RECOVERY_CODES_INPUT = 4096;
  /** Most recovery codes in one item. */
  public static final int MAX_RECOVERY_CODES = 50;
  /** Length of a generated backup passphrase. */
  public static final int GENERATED_LENGTH = 24;

  public static final String TOO_LONG = "secret.too_long";
  public static final String NOT_BASE32 = "secret.not_base32";
  public static final String OTPAUTH_INVALID = "secret.otpauth_invalid";
  public static final String NO_CODES = "secret.no_codes";
  public static final String TOO_MANY_CODES = "secret.too_many_codes";
  public static final String DUPLICATE_CODE = "secret.duplicate_code";
  public static final String CONTROL_CHARACTER = "secret.control_character";

  private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  private static final String OTPAUTH_TOTP = "otpauth://totp/";
  /** Built once and shared: {@link PasswordPolicy} is immutable. Documents are mutable, so each caller gets its own. */
  private static final Map<CredentialKind, PasswordPolicy> POLICIES = policies();
  private static final PasswordPolicy BACKUP_PASSPHRASE_GENERATION = backupPassphraseGeneration();

  private CredentialKinds() {
  }

  /**
   * A fresh copy of a kind's built-in policy document, loaded from the classpath on each call, so a caller that changes
   * it affects no one else.
   *
   * @throws IllegalArgumentException for {@link CredentialKind#LOGIN}, whose rules are the account's or a website's
   */
  public static PasswordPolicyDocument document(CredentialKind kind) {
    return load(builtIn(kind));
  }

  /** The runtime policy of a kind's built-in document, shared because {@link PasswordPolicy} is immutable. */
  public static PasswordPolicy policy(CredentialKind kind) {
    builtIn(kind);
    return POLICIES.get(kind);
  }

  /**
   * The policy Keynest generates a secret of this kind under: for a backup passphrase, {@value #GENERATED_LENGTH}
   * letters and digits without ambiguous characters or runs of more than 4.
   *
   * @throws IllegalArgumentException for a kind Keynest does not generate, and for {@link CredentialKind#LOGIN}
   */
  public static PasswordPolicy generationPolicy(CredentialKind kind) {
    Objects.requireNonNull(kind, "kind");
    if (kind != CredentialKind.BACKUP_PASSPHRASE) {
      throw new IllegalArgumentException("Keynest does not generate this kind");
    }
    return BACKUP_PASSPHRASE_GENERATION;
  }

  /** Checks a secret against its kind's built-in rules. */
  public static ValidationResult validate(CredentialKind kind, String secret, String usernameOrEmail) {
    return validate(kind, secret, usernameOrEmail, policy(kind));
  }

  /**
   * Checks a secret against the given rules for its kind, such as the kind's rules with the account's blocked strings
   * added. Authenticator keys are normalized first and recovery codes are checked one by one.
   *
   * @throws IllegalArgumentException for {@link CredentialKind#LOGIN}
   */
  public static ValidationResult validate(CredentialKind kind, String secret, String usernameOrEmail,
    PasswordPolicy policy) {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(policy, "policy");
    return switch (kind) {
      case LOGIN -> throw new IllegalArgumentException("a login uses the account's or a website's rules");
      case BACKUP_PASSPHRASE -> validateBackupPassphrase(secret, policy, usernameOrEmail);
      case API_TOKEN -> PasswordValidator.validate(secret, policy, usernameOrEmail);
      case AUTHENTICATOR_KEY -> validateAuthenticatorKey(secret, policy);
      case RECOVERY_CODES -> validateRecoveryCodes(secret, policy);
    };
  }

  /**
   * The base32 key of an authenticator key or {@code otpauth://totp/} link, with spaces, hyphens and padding removed
   * and letters upper-cased, or {@code null} when the input is not one. The length is not checked here.
   */
  public static String authenticatorKey(String secret) {
    if (secret == null || secret.length() > MAX_AUTHENTICATOR_INPUT) {
      return null;
    }
    String trimmed = secret.strip();
    String raw = trimmed.regionMatches(true, 0, "otpauth:", 0, "otpauth:".length()) ? otpauthSecret(trimmed) : trimmed;
    if (raw == null) {
      return null;
    }
    StringBuilder key = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char c = raw.charAt(i);
      if (c == ' ' || c == '-' || c == '=') {
        continue;
      }
      // Only ASCII letters are upper-cased: Unicode casing maps some other letters (such as U+017F) onto base32.
      char upper = c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c;
      if (BASE32.indexOf(upper) < 0) {
        return null;
      }
      key.append(upper);
    }
    return key.toString();
  }

  /**
   * The codes of a recovery code list: each non-empty line, trimmed. Nothing is checked here, and the work grows with the
   * input, so callers bound it first (as {@link #validate} does with {@value #MAX_RECOVERY_CODES_INPUT} characters).
   */
  public static List<String> recoveryCodes(String secret) {
    List<String> codes = new ArrayList<>();
    if (secret == null) {
      return codes;
    }
    for (String line : secret.split("\r\n|\r|\n", -1)) {
      String code = line.strip();
      if (!code.isEmpty()) {
        codes.add(code);
      }
    }
    return codes;
  }

  /**
   * The list without the code at {@code index} (counted from 0 in {@link #recoveryCodes(String)}), one code per line.
   * Callers bound the input first, as for {@link #recoveryCodes(String)}.
   *
   * @throws IllegalArgumentException when the index is outside the list, or when it would remove the last code
   */
  public static String withoutRecoveryCode(String secret, int index) {
    List<String> codes = recoveryCodes(secret);
    if (index < 0 || index >= codes.size()) {
      throw new IllegalArgumentException("no recovery code at that position");
    }
    if (codes.size() == 1) {
      throw new IllegalArgumentException("the last recovery code cannot be removed; replace the list instead");
    }
    codes.remove(index);
    return String.join("\n", codes);
  }

  private static ValidationResult validateAuthenticatorKey(String secret, PasswordPolicy policy) {
    if (secret == null || secret.isBlank()) {
      return ValidationResult.failed(List.of("password.required"));
    }
    if (secret.length() > MAX_AUTHENTICATOR_INPUT) {
      return ValidationResult.failed(List.of(TOO_LONG));
    }
    boolean link = secret.strip().regionMatches(true, 0, "otpauth:", 0, "otpauth:".length());
    String key = authenticatorKey(secret);
    if (key == null || key.isEmpty()) {
      return ValidationResult
        .failed(List.of(link && otpauthSecret(secret.strip()) == null ? OTPAUTH_INVALID : NOT_BASE32));
    }
    return PasswordValidator.validate(key, policy, null);
  }

  private static ValidationResult validateBackupPassphrase(String secret, PasswordPolicy policy,
    String usernameOrEmail) {
    ValidationResult result = PasswordValidator.validate(secret, policy, usernameOrEmail);
    if (secret == null || secret.chars().noneMatch(Character::isISOControl)) {
      return result;
    }
    Set<String> violations = new LinkedHashSet<>(result.violations());
    violations.add(CONTROL_CHARACTER);
    return ValidationResult.failed(List.copyOf(violations));
  }

  private static ValidationResult validateRecoveryCodes(String secret, PasswordPolicy policy) {
    if (secret == null || secret.isBlank()) {
      return ValidationResult.failed(List.of(NO_CODES));
    }
    if (secret.length() > MAX_RECOVERY_CODES_INPUT) {
      return ValidationResult.failed(List.of(TOO_LONG));
    }
    List<String> codes = recoveryCodes(secret);
    Set<String> violations = new LinkedHashSet<>();
    if (codes.size() > MAX_RECOVERY_CODES) {
      violations.add(TOO_MANY_CODES);
    }
    Set<String> seen = new HashSet<>();
    for (String code : codes) {
      if (!seen.add(code.toLowerCase(Locale.ROOT))) {
        violations.add(DUPLICATE_CODE);
      }
      violations.addAll(PasswordValidator.validate(code, policy, null).violations());
    }
    return violations.isEmpty() ? ValidationResult.ok() : ValidationResult.failed(List.copyOf(violations));
  }

  /**
   * The decoded {@code secret} parameter of an {@code otpauth://totp/} link, or {@code null} when the link is not
   * printable ASCII, is not a TOTP link, has no query, or has no or more than one {@code secret}.
   */
  private static String otpauthSecret(String link) {
    for (int i = 0; i < link.length(); i++) {
      char c = link.charAt(i);
      if (c < 0x21 || c > 0x7e) {
        return null;
      }
    }
    if (!link.regionMatches(true, 0, OTPAUTH_TOTP, 0, OTPAUTH_TOTP.length())) {
      return null;
    }
    int query = link.indexOf('?');
    if (query < 0) {
      return null;
    }
    String found = null;
    for (String parameter : link.substring(query + 1).split("&", -1)) {
      int equals = parameter.indexOf('=');
      String name = equals < 0 ? parameter : parameter.substring(0, equals);
      if (!name.equalsIgnoreCase("secret")) {
        continue;
      }
      if (found != null || equals < 0) {
        return null;
      }
      try {
        found = URLDecoder.decode(parameter.substring(equals + 1), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException malformed) {
        return null;
      }
    }
    return found == null || found.isEmpty() ? null : found;
  }

  private static String builtIn(CredentialKind kind) {
    Objects.requireNonNull(kind, "kind");
    return kind.policyId()
      .orElseThrow(() -> new IllegalArgumentException("a login uses the account's or a website's rules"));
  }

  private static PasswordPolicyDocument load(String id) {
    PasswordPolicyDocument document = PasswordPolicyLoader.loadClasspath("/policies/" + id + ".json");
    if (!document.id().equals(id)) {
      throw new IllegalStateException("kind policy document has the wrong id");
    }
    return document;
  }

  private static Map<CredentialKind, PasswordPolicy> policies() {
    Map<CredentialKind, PasswordPolicy> policies = new EnumMap<>(CredentialKind.class);
    for (CredentialKind kind : CredentialKind.values()) {
      kind.policyId().ifPresent(id -> policies.put(kind, load(id).toRuntimePolicy()));
    }
    return Map.copyOf(policies);
  }

  private static PasswordPolicy backupPassphraseGeneration() {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode sets = mapper.createObjectNode();
    sets.putArray("allowed").add("upper").add("lower").add("digit");
    return PasswordPolicy.builder().id(CredentialKind.BACKUP_PASSPHRASE.policyId().orElseThrow())
      .minLength(GENERATED_LENGTH).maxLength(GENERATED_LENGTH).requireUpper(false).requireLower(false)
      .requireDigit(false).requireSymbol(false).minCategories(0).excludeAmbiguous(true).forbidWhitespace(true)
      .forbidUsernameSubstring(true).maxAgeDays(null).characterRules(PasswordPolicyLoader.characterRules(sets))
      .maxConsecutive(4).build();
  }
}
