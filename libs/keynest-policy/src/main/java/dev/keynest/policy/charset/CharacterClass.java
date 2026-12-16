package dev.keynest.policy.charset;

import java.util.Locale;

/**
 * Named character classes shared with the Password Rules language. All are printable ASCII.
 */
public enum CharacterClass {
  UPPER("upper", "ABCDEFGHIJKLMNOPQRSTUVWXYZ"), LOWER("lower", "abcdefghijklmnopqrstuvwxyz"), DIGIT("digit",
    "0123456789"),
  /** Printable ASCII that is not a letter or a digit, including the space. */
  SPECIAL("special", " !\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~");

  private final String wireName;
  private final String characters;

  CharacterClass(String wireName, String characters) {
    this.wireName = wireName;
    this.characters = characters;
  }

  public String wireName() {
    return wireName;
  }

  public String characters() {
    return characters;
  }

  public static CharacterClass fromWire(String value) {
    if (value != null) {
      String lower = value.toLowerCase(Locale.ROOT);
      for (CharacterClass candidate : values()) {
        if (candidate.wireName.equals(lower)) {
          return candidate;
        }
      }
    }
    throw new IllegalArgumentException("unknown character class: " + value);
  }
}
