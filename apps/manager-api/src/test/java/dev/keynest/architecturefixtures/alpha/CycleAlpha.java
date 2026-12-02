package dev.keynest.architecturefixtures.alpha;

import dev.keynest.architecturefixtures.beta.CycleBeta;

/** Deliberately invalid test bytecode: forms a cycle with {@link CycleBeta}. */
public class CycleAlpha {
  private CycleBeta beta;
}
