package dev.keynest.manager.auth.secondfactor;

import java.time.Instant;

/** Test access to the authenticator side of TOTP: what an app would show for a Base32 secret at a moment. */
public final class TotpCodes {
  private TotpCodes() {
  }

  public static String at(String base32Secret, Instant when) {
    return Totp.code(decode(base32Secret), Totp.step(when), Totp.DIGITS);
  }

  public static byte[] decode(String base32) {
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    byte[] out = new byte[base32.length() * 5 / 8];
    int buffer = 0;
    int bits = 0;
    int index = 0;
    for (char c : base32.toCharArray()) {
      buffer = (buffer << 5) | alphabet.indexOf(c);
      bits += 5;
      if (bits >= 8) {
        out[index++] = (byte) (buffer >> (bits - 8));
        bits -= 8;
      }
    }
    return out;
  }
}
