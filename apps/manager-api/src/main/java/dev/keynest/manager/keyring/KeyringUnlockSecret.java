package dev.keynest.manager.keyring;

import dev.keynest.manager.config.KeyringProperties;

import java.io.Console;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Builds the keyring file's codec from the unlock settings (ADR-0026 §2). The secret comes from
 * {@code KEYNEST_KEYRING_UNLOCK_FILE}, or, when that is not set, from a prompt on an attached terminal; a start with
 * neither refuses. Neither the secret nor its length is ever logged or put in a message.
 */
final class KeyringUnlockSecret {

  static final String NO_SECRET = "keyring refused: keynest.keyring.unlock=passphrase needs the unlock secret; set "
    + "KEYNEST_KEYRING_UNLOCK_FILE (keynest.keyring.unlock-file), or start Keynest from a terminal to type it";

  /** Where a secret typed at startup comes from; tests replace it. */
  interface Prompt {
    /** The typed secret, or {@code null} when no terminal is attached. */
    char[] read();
  }

  private KeyringUnlockSecret() {
  }

  /** The codec the current settings describe: the default mode, or unlock mode with the current secret. */
  static KeyringFileCodec current(KeyringProperties properties, KeyringBackupFile format, SecureRandom random,
    Prompt prompt) {
    if (properties.getUnlock() != KeyringProperties.Unlock.PASSPHRASE)
      return KeyringFileCodec.plain();
    String file = strip(properties.getUnlockFile());
    char[] secret;
    if (!file.isEmpty()) {
      secret = KeyringPassphrase.read(Path.of(file), KeyringPassphrase.Secret.UNLOCK);
    } else {
      secret = prompt.read();
      if (secret == null)
        throw new IllegalStateException(NO_SECRET);
      try {
        KeyringPassphrase.check(secret, KeyringPassphrase.Secret.UNLOCK);
      } catch (RuntimeException e) {
        Arrays.fill(secret, '\0');
        throw e;
      }
    }
    return KeyringFileCodec.passphrase(format, secret, random);
  }

  /**
   * The codec an unlock change writes with: unlock mode with the secret in {@code KEYNEST_KEYRING_NEW_UNLOCK_FILE} when
   * that is set, and the default mode otherwise. The new secret is only ever read from a file, so the operator can keep
   * a copy before the change.
   */
  static KeyringFileCodec target(KeyringProperties properties, KeyringBackupFile format, SecureRandom random) {
    String file = strip(properties.getNewUnlockFile());
    if (file.isEmpty())
      return KeyringFileCodec.plain();
    return KeyringFileCodec.passphrase(format,
      KeyringPassphrase.read(Path.of(file), KeyringPassphrase.Secret.NEW_UNLOCK), random);
  }

  /**
   * Reads the secret from the attached terminal, without echo. On Java 22 and later {@link System#console()} can return
   * a console that is not a terminal, so {@code Console.isTerminal()} is also checked where it exists.
   */
  static Prompt terminal() {
    return () -> {
      Console console = System.console();
      if (console == null || !isTerminal(console))
        return null;
      return console.readPassword("Keynest keyring unlock secret: ");
    };
  }

  private static boolean isTerminal(Console console) {
    try {
      Method method = Console.class.getMethod("isTerminal");
      return (Boolean) method.invoke(console);
    } catch (NoSuchMethodException e) {
      return true;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  private static String strip(String value) {
    return value == null ? "" : value.strip();
  }
}
