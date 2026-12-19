package dev.keynest.generate;

import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A generated backup passphrase (ADR-0031 §1) always passes the kind's own rules. */
class CredentialKindGenerationTest {

  @Test
  void generatedBackupPassphrasesPassTheKindsRules() {
    PasswordGenerator generator = new PasswordGenerator();
    for (int i = 0; i < 500; i++) {
      String passphrase = generator.generate(CredentialKinds.generationPolicy(CredentialKind.BACKUP_PASSPHRASE));
      assertEquals(CredentialKinds.GENERATED_LENGTH, passphrase.length());
      assertTrue(CredentialKinds.validate(CredentialKind.BACKUP_PASSPHRASE, passphrase, null).valid());
    }
  }
}
