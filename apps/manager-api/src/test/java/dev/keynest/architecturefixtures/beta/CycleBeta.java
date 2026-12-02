package dev.keynest.architecturefixtures.beta;

import dev.keynest.architecturefixtures.alpha.CycleAlpha;

/** Deliberately invalid test bytecode: forms a cycle with {@link CycleAlpha}. */
public class CycleBeta {
  private CycleAlpha alpha;
}
