package dev.keynest.manager.anchor;

import java.security.MessageDigest;
import java.util.Arrays;

/**
 * What the anchor holds for one vault item (ADR-0025 §2): its envelope generation, a SHA-256 digest of its envelope
 * bytes and a SHA-256 digest of the canonical encoding of its details. Digests are copied in and out.
 */
public final class AnchorItemState {

  public static final int DIGEST_LENGTH = 32;

  private final long generation;
  private final byte[] envelopeDigest;
  private final byte[] detailsDigest;

  public AnchorItemState(long generation, byte[] envelopeDigest, byte[] detailsDigest) {
    if (generation < 1)
      throw new IllegalArgumentException("generation starts at 1");
    if (envelopeDigest == null || envelopeDigest.length != DIGEST_LENGTH)
      throw new IllegalArgumentException("envelope digest must be 32 bytes");
    if (detailsDigest == null || detailsDigest.length != DIGEST_LENGTH)
      throw new IllegalArgumentException("details digest must be 32 bytes");
    this.generation = generation;
    this.envelopeDigest = envelopeDigest.clone();
    this.detailsDigest = detailsDigest.clone();
  }

  public long generation() {
    return generation;
  }

  public byte[] envelopeDigest() {
    return envelopeDigest.clone();
  }

  public byte[] detailsDigest() {
    return detailsDigest.clone();
  }

  /** True when the envelope digest is the same, compared in constant time. */
  public boolean sameEnvelope(AnchorItemState other) {
    return MessageDigest.isEqual(envelopeDigest, other.envelopeDigest);
  }

  /** True when the details digest is the same, compared in constant time. */
  public boolean sameDetails(AnchorItemState other) {
    return MessageDigest.isEqual(detailsDigest, other.detailsDigest);
  }

  byte[] envelopeDigestForEncoding() {
    return envelopeDigest;
  }

  byte[] detailsDigestForEncoding() {
    return detailsDigest;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof AnchorItemState state && generation == state.generation && sameEnvelope(state)
      && sameDetails(state);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(generation) + Arrays.hashCode(envelopeDigest);
  }

  /** Names only the generation: digests are not content, but they have no place in logs either. */
  @Override
  public String toString() {
    return "AnchorItemState[generation " + generation + "]";
  }
}
