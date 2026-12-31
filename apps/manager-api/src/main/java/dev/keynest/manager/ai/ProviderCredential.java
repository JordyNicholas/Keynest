package dev.keynest.manager.ai;

import java.util.Arrays;

/** One invocation only. Transport strings/runtime copies cannot be reliably erased. */
public final class ProviderCredential implements AutoCloseable {
  private char[] value;

  public ProviderCredential(String supplied) {
    if (supplied == null || supplied.isEmpty())
      throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_REQUIRED);
    if (supplied.length() > 4096 || supplied.chars().anyMatch(c -> c < 33 || c > 126)) {
      throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
    }
    value = supplied.toCharArray();
  }

  /** For a server that needs no key (ADR-0042 §4): it is never sent, and it never appears in an answer. */
  static ProviderCredential none() {
    return new ProviderCredential();
  }

  private ProviderCredential() {
    value = new char[0];
  }

  /** The key as ASCII bytes, to be sealed; the caller clears them. */
  byte[] toBytes() {
    byte[] bytes = new byte[value.length];
    for (int i = 0; i < value.length; i++)
      bytes[i] = (byte) value[i];
    return bytes;
  }

  /** A saved key that was just opened (ADR-0041 §3). Takes the bytes and clears them. */
  static ProviderCredential opened(byte[] bytes) {
    char[] characters = new char[bytes.length];
    try {
      for (int i = 0; i < bytes.length; i++)
        characters[i] = (char) (bytes[i] & 0xff);
      return new ProviderCredential(characters);
    } finally {
      Arrays.fill(bytes, (byte) 0);
      Arrays.fill(characters, '\0');
    }
  }

  private ProviderCredential(char[] characters) {
    if (characters.length == 0)
      throw new AiFailure(AiFailure.Code.AI_SAVED_KEY_UNAVAILABLE);
    value = characters.clone();
  }

  String transportValue() {
    if (value.length == 0)
      throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
    return new String(value);
  }

  public boolean appearsIn(String text) {
    if (text == null || value.length == 0)
      return false;
    for (int start = 0; start <= text.length() - value.length; start++) {
      int index = 0;
      while (index < value.length && text.charAt(start + index) == value[index])
        index++;
      if (index == value.length)
        return true;
    }
    return false;
  }

  @Override
  public String toString() {
    return "ProviderCredential[REDACTED]";
  }
  @Override
  public void close() {
    Arrays.fill(value, '\0');
    value = new char[0];
  }
}
