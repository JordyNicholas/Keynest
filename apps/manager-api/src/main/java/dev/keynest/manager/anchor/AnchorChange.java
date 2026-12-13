package dev.keynest.manager.anchor;

import java.util.Objects;
import java.util.Optional;

/** The next state a write intends for one item: a new state, or its removal (ADR-0025 §2, write order). */
public final class AnchorChange {

  private final AnchorItemState next;

  private AnchorChange(AnchorItemState next) {
    this.next = next;
  }

  public static AnchorChange to(AnchorItemState next) {
    return new AnchorChange(Objects.requireNonNull(next, "next"));
  }

  public static AnchorChange removal() {
    return new AnchorChange(null);
  }

  /** The intended state, or empty for a removal. */
  public Optional<AnchorItemState> next() {
    return Optional.ofNullable(next);
  }

  public boolean removes() {
    return next == null;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof AnchorChange change && Objects.equals(next, change.next);
  }

  @Override
  public int hashCode() {
    return Objects.hashCode(next);
  }

  @Override
  public String toString() {
    return next == null ? "AnchorChange[removal]" : "AnchorChange[" + next + "]";
  }
}
