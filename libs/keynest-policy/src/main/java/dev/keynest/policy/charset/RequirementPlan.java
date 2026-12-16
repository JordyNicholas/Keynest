package dev.keynest.policy.charset;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

/**
 * What a version 2 password must contain, reduced to a small search so the policy can tell whether any password meets it
 * and the generator can meet it within a chosen length.
 *
 * <p>Each requirement is a pool: one per required type flag and one per required character group, each holding the allowed
 * characters that meet it. A character can meet several pools at once, so the fewest characters a password needs is a
 * covering problem; with at most twelve pools and four character types the whole state space has at most 65,536 states,
 * which this class searches once when the policy is built.
 */
public final class RequirementPlan {

  /** The four character types, in the order the validator counts them: upper, lower, digit, symbol. */
  private static final List<IntPredicate> TYPES = List.of(Character::isUpperCase, Character::isLowerCase,
    Character::isDigit, c -> !Character.isLetterOrDigit(c) && !Character.isWhitespace(c));

  private final String allowed;
  private final int poolCount;
  private final int minCategories;
  private final boolean trackTypes;
  private final int[] masks;
  private final int[] distance;

  private RequirementPlan(String allowed, List<IntPredicate> pools, int minCategories) {
    this.allowed = allowed;
    this.poolCount = pools.size();
    this.minCategories = minCategories;
    this.trackTypes = minCategories > 0;
    this.masks = new int[allowed.length()];
    for (int i = 0; i < allowed.length(); i++) {
      char c = allowed.charAt(i);
      int mask = 0;
      for (int p = 0; p < poolCount; p++) {
        if (pools.get(p).test(c)) {
          mask |= 1 << p;
        }
      }
      if (trackTypes) {
        for (int t = 0; t < TYPES.size(); t++) {
          if (TYPES.get(t).test(c)) {
            mask |= 1 << (poolCount + t);
          }
        }
      }
      masks[i] = mask;
    }
    int[] distinct = Arrays.stream(masks).distinct().toArray();
    int states = 1 << (poolCount + (trackTypes ? TYPES.size() : 0));
    this.distance = new int[states];
    // Adding a character only sets bits, so every successor of a state is numerically larger: fill from the top down.
    for (int state = states - 1; state >= 0; state--) {
      if (isGoal(state)) {
        distance[state] = 0;
        continue;
      }
      int best = Integer.MAX_VALUE;
      for (int mask : distinct) {
        int next = state | mask;
        if (next != state && distance[next] != Integer.MAX_VALUE) {
          best = Math.min(best, distance[next] + 1);
        }
      }
      distance[state] = best;
    }
  }

  /**
   * Builds the plan for a version 2 policy.
   *
   * @param allowed the policy's effective allowed characters, not empty
   * @param flags the required type flags in validator order: upper, lower, digit, symbol
   * @param groups the required character groups
   * @param minCategories how many of the four character types a password must hold
   */
  public static RequirementPlan of(String allowed, boolean[] flags, List<CharacterSet> groups, int minCategories) {
    Objects.requireNonNull(allowed, "allowed");
    if (flags.length != TYPES.size()) {
      throw new IllegalArgumentException("flags must hold four entries");
    }
    List<IntPredicate> pools = new ArrayList<>();
    for (int t = 0; t < flags.length; t++) {
      if (flags[t]) {
        pools.add(TYPES.get(t));
      }
    }
    for (CharacterSet group : groups) {
      pools.add(group::contains);
    }
    return new RequirementPlan(allowed, pools, minCategories);
  }

  private boolean isGoal(int state) {
    int poolMask = (1 << poolCount) - 1;
    if ((state & poolMask) != poolMask) {
      return false;
    }
    return !trackTypes || Integer.bitCount(state >>> poolCount) >= minCategories;
  }

  /** The fewest characters a password needs to meet every requirement, or {@link Integer#MAX_VALUE} if none can. */
  public int minimumCharacters() {
    return distance[0];
  }

  /**
   * Picks the characters a password of {@code length} characters must hold, choosing at random among the allowed
   * characters that make progress while keeping the rest reachable within the length.
   *
   * @param next draws a random index below its argument
   * @return the chosen characters, at most {@code length} of them, in the order they were chosen
   */
  public String pick(int length, java.util.function.IntUnaryOperator next) {
    if (minimumCharacters() > length) {
      throw new IllegalArgumentException("the requirements need more characters than the length allows");
    }
    StringBuilder chosen = new StringBuilder();
    int state = 0;
    int[] candidates = new int[allowed.length()];
    while (!isGoal(state)) {
      int count = 0;
      for (int i = 0; i < masks.length; i++) {
        int nextState = state | masks[i];
        if (nextState != state && distance[nextState] != Integer.MAX_VALUE
          && chosen.length() + 1 + distance[nextState] <= length) {
          candidates[count++] = i;
        }
      }
      // The length check above keeps at least one candidate: the one on a shortest path from this state.
      int choice = candidates[next.applyAsInt(count)];
      chosen.append(allowed.charAt(choice));
      state |= masks[choice];
    }
    return chosen.toString();
  }
}
