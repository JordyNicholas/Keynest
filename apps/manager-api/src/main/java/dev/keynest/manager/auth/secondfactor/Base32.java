package dev.keynest.manager.auth.secondfactor;

/** RFC 4648 Base32 without padding, the form authenticator apps take in an {@code otpauth://} URI. Encoding only. */
final class Base32 {
  private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

  private Base32() {
  }

  static String encode(byte[] bytes) {
    StringBuilder out = new StringBuilder((bytes.length * 8 + 4) / 5);
    int buffer = 0;
    int bits = 0;
    for (byte value : bytes) {
      buffer = buffer << 8 | value & 0xff;
      bits += 8;
      while (bits >= 5) {
        out.append(ALPHABET[buffer >>> bits - 5 & 0x1f]);
        bits -= 5;
      }
    }
    if (bits > 0)
      out.append(ALPHABET[buffer << 5 - bits & 0x1f]);
    return out.toString();
  }
}
