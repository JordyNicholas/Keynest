package dev.keynest.policy.kind;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.ValidationResult;
import dev.keynest.policy.schema.PasswordPolicyDocument;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Credential kinds (ADR-0031 step 1): the built-in documents, the format checks and the shared vectors. */
class CredentialKindsTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void javaChecksMatchTheSharedVectors() throws IOException {
    JsonNode vectors;
    try (InputStream in = CredentialKindsTest.class.getResourceAsStream("/vectors/credential-kind-checks.json")) {
      assertNotNull(in, "shared vectors missing");
      vectors = MAPPER.readTree(in);
    }
    Set<CredentialKind> covered = new HashSet<>();
    int checked = 0;
    for (JsonNode vector : vectors.get("cases")) {
      CredentialKind kind = CredentialKind.fromWire(vector.get("kind").asText());
      String secret = vector.get("secret").asText();
      Set<String> expected = new HashSet<>();
      vector.get("violations").forEach(code -> expected.add(code.asText()));
      ValidationResult result = CredentialKinds.validate(kind, secret, vector.path("username").asText(null));
      assertEquals(expected, new HashSet<>(result.violations()), kind.wireValue() + " case " + checked);
      assertEquals(expected.isEmpty(), result.valid());
      covered.add(kind);
      checked++;
    }
    assertEquals(Set.of(CredentialKind.BACKUP_PASSPHRASE, CredentialKind.API_TOKEN, CredentialKind.AUTHENTICATOR_KEY,
      CredentialKind.RECOVERY_CODES), covered);
    assertTrue(checked >= 30, "too few shared checks: " + checked);
  }

  @Test
  void everyKindButLoginHasItsOwnDocumentUnderTheReservedPrefix() {
    for (CredentialKind kind : CredentialKind.values()) {
      if (kind == CredentialKind.LOGIN) {
        assertTrue(kind.policyId().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> CredentialKinds.document(kind));
        assertThrows(IllegalArgumentException.class, () -> CredentialKinds.validate(kind, "x", null));
        continue;
      }
      PasswordPolicyDocument document = CredentialKinds.document(kind);
      assertEquals(kind.policyId().orElseThrow(), document.id());
      assertTrue(document.id().startsWith(CredentialKind.RESERVED_PREFIX));
      assertNull(CredentialKinds.policy(kind).maxAgeDays(), "kinds have no calendar expiry");
      assertEquals(kind, CredentialKind.fromWire(kind.wireValue()));
    }
    assertTrue(CredentialKind.LOGIN.generated());
    assertTrue(CredentialKind.BACKUP_PASSPHRASE.generated());
    assertFalse(CredentialKind.API_TOKEN.generated());
    assertFalse(CredentialKind.AUTHENTICATOR_KEY.generated());
    assertFalse(CredentialKind.RECOVERY_CODES.generated());
  }

  @Test
  void changingAReturnedDocumentChangesNothingForOthers() {
    PasswordPolicyDocument document = CredentialKinds.document(CredentialKind.API_TOKEN);
    document.rules().minLength = 1;
    document.rules().forbidWhitespace = false;
    assertEquals(List.of("password.whitespace_forbidden"),
      CredentialKinds.validate(CredentialKind.API_TOKEN, "token with space", null).violations());
    assertEquals(8, CredentialKinds.document(CredentialKind.API_TOKEN).rules().minLength);
    assertEquals(8, CredentialKinds.policy(CredentialKind.API_TOKEN).minLength());
  }

  @Test
  void unknownKindsAreRefusedWithoutEchoingTheValue() {
    IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
      () -> CredentialKind.fromWire("secure-note"));
    assertFalse(refused.getMessage().contains("secure-note"));
    assertThrows(IllegalArgumentException.class, () -> CredentialKind.fromWire("LOGIN"));
  }

  @Test
  void kindAndPolicyIdMustAgree() {
    assertTrue(CredentialKind.LOGIN.agreesWith("keynest.default.v1"));
    assertTrue(CredentialKind.LOGIN.agreesWith("keynest.site.example.com.2026-12-16"));
    assertFalse(CredentialKind.LOGIN.agreesWith("keynest.kind.api-token.v1"));
    assertFalse(CredentialKind.LOGIN.agreesWith("Keynest.Kind.api-token.v1"));
    assertFalse(CredentialKind.LOGIN.agreesWith(null));
    assertTrue(CredentialKind.API_TOKEN.agreesWith("keynest.kind.api-token.v1"));
    assertFalse(CredentialKind.API_TOKEN.agreesWith("keynest.kind.recovery-codes.v1"));
    assertFalse(CredentialKind.API_TOKEN.agreesWith("keynest.default.v1"));
    assertTrue(CredentialKind.isReservedPolicyId("KEYNEST.KIND.anything"));
    assertFalse(CredentialKind.isReservedPolicyId("keynest.kinder.v1"));
  }

  @Test
  void authenticatorKeysAreNormalized() {
    assertEquals("JBSWY3DPEHPK3PXP", CredentialKinds.authenticatorKey(" jbsw-y3dp ehpk 3pxp== "));
    assertEquals("JBSWY3DPEHPK3PXP",
      CredentialKinds.authenticatorKey("otpauth://totp/A%20B:c?issuer=A%20B&secret=JBSW%20Y3DP%20EHPK%203PXP"));
    assertNull(CredentialKinds.authenticatorKey("otpauth://totp/A?secret=JBSWY3DPEHPK3PXP&issuer=Ä"));
    assertNull(CredentialKinds.authenticatorKey("otpauth://totp/A?secret=%ZZ"));
    assertNull(CredentialKinds.authenticatorKey("otpauth://totp/A?secret"));
    assertNull(CredentialKinds.authenticatorKey("otpauth://totp/A?secret="));
    assertNull(CredentialKinds.authenticatorKey("otpauth://totp/A"));
    assertNull(CredentialKinds.authenticatorKey("JBSWY3DP\tEHPK3PXP"));
    assertNull(CredentialKinds.authenticatorKey(null));
  }

  @Test
  void oversizedInputsAreRefusedBeforeParsing() {
    String longKey = "A".repeat(CredentialKinds.MAX_AUTHENTICATOR_INPUT + 1);
    assertEquals(List.of(CredentialKinds.TOO_LONG),
      CredentialKinds.validate(CredentialKind.AUTHENTICATOR_KEY, longKey, null).violations());
    assertNull(CredentialKinds.authenticatorKey(longKey));
    assertEquals(List.of("password.too_long"),
      CredentialKinds.validate(CredentialKind.AUTHENTICATOR_KEY, "A".repeat(129), null).violations());
    String longList = "abcd\n".repeat(CredentialKinds.MAX_RECOVERY_CODES_INPUT / 5 + 1);
    assertEquals(List.of(CredentialKinds.TOO_LONG),
      CredentialKinds.validate(CredentialKind.RECOVERY_CODES, longList, null).violations());
  }

  @Test
  void recoveryCodeListsHaveAtMostFiftyCodes() {
    StringBuilder fifty = new StringBuilder();
    for (int i = 0; i < 50; i++) {
      fifty.append(String.format("code-%04d%n", i));
    }
    assertTrue(CredentialKinds.validate(CredentialKind.RECOVERY_CODES, fifty.toString(), null).valid());
    assertEquals(50, CredentialKinds.recoveryCodes(fifty.toString()).size());
    String fiftyOne = fifty + "code-9999";
    assertEquals(List.of(CredentialKinds.TOO_MANY_CODES),
      CredentialKinds.validate(CredentialKind.RECOVERY_CODES, fiftyOne, null).violations());
  }

  @Test
  void aUsedRecoveryCodeIsRemovedButNeverTheLast() {
    String list = "one-1111\n two-2222 \r\nthree-3333\n";
    assertEquals(List.of("one-1111", "two-2222", "three-3333"), CredentialKinds.recoveryCodes(list));
    assertEquals("one-1111\nthree-3333", CredentialKinds.withoutRecoveryCode(list, 1));
    assertThrows(IllegalArgumentException.class, () -> CredentialKinds.withoutRecoveryCode(list, 3));
    assertThrows(IllegalArgumentException.class, () -> CredentialKinds.withoutRecoveryCode(list, -1));
    assertThrows(IllegalArgumentException.class, () -> CredentialKinds.withoutRecoveryCode("only-1111", 0));
    assertTrue(CredentialKinds.recoveryCodes(null).isEmpty());
  }

  @Test
  void backupPassphrasesCanCarryTheAccountsBlockedStrings() {
    PasswordPolicy base = CredentialKinds.policy(CredentialKind.BACKUP_PASSPHRASE);
    PasswordPolicy withBlocked = PasswordPolicy.builder().id(base.id()).minLength(base.minLength())
      .maxLength(base.maxLength()).requireUpper(false).requireLower(false).requireDigit(false).requireSymbol(false)
      .minCategories(0).excludeAmbiguous(false).forbidWhitespace(false).forbidUsernameSubstring(true).maxAgeDays(null)
      .maxConsecutive(base.maxConsecutive()).bannedSubstrings(List.of("keynest")).build();
    ValidationResult refused = CredentialKinds.validate(CredentialKind.BACKUP_PASSPHRASE,
      "my keynest backup passphrase", null, withBlocked);
    assertEquals(List.of("password.banned_substring"), refused.violations());
  }

  @Test
  void onlyBackupPassphrasesHaveAGenerationPolicy() {
    PasswordPolicy generation = CredentialKinds.generationPolicy(CredentialKind.BACKUP_PASSPHRASE);
    assertEquals(CredentialKinds.GENERATED_LENGTH, generation.minLength());
    assertEquals(CredentialKinds.GENERATED_LENGTH, generation.maxLength());
    String allowed = PasswordValidator.charsetFor(generation);
    assertTrue(allowed.chars().allMatch(Character::isLetterOrDigit));
    assertTrue(allowed.chars().noneMatch(c -> PasswordValidator.AMBIGUOUS.indexOf(c) >= 0));
    for (CredentialKind kind : List.of(CredentialKind.LOGIN, CredentialKind.API_TOKEN, CredentialKind.AUTHENTICATOR_KEY,
      CredentialKind.RECOVERY_CODES)) {
      assertThrows(IllegalArgumentException.class, () -> CredentialKinds.generationPolicy(kind));
    }
  }
}
