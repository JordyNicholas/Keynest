package dev.keynest.manager.helper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * The digest of the one exact thing a passkey challenge is made for (ADR-0047 §4): every part with its length before it,
 * so that two different things never read the same. The kind of step comes first.
 */
final class StepContent {
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final DataOutputStream out = new DataOutputStream(bytes);

  StepContent(String step) {
    with("keynest:agent-step:v1").with(step);
  }

  StepContent with(Object part) {
    return with(part.toString().getBytes(StandardCharsets.UTF_8));
  }

  StepContent with(byte[] part) {
    try {
      out.writeInt(part.length);
      out.write(part);
      return this;
    } catch (IOException impossible) {
      throw new IllegalStateException("step content could not be written");
    }
  }

  /** In lower-case hexadecimal. */
  String digest() {
    return HexFormat.of().formatHex(Secrets.sha256(bytes.toByteArray()));
  }
}
