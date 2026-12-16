package dev.keynest.generate;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.ValidationResult;
import dev.keynest.policy.charset.RequirementPlan;

import java.security.SecureRandom;
import java.util.Objects;

/**
 * Generates passwords that must satisfy the same {@link PasswordPolicy} used for validation.
 */
public final class PasswordGenerator {

  private static final int DEFAULT_MAX_ATTEMPTS = 10_000;

  private final SecureRandom random;
  private final int maxAttempts;

  public PasswordGenerator() {
    this(new SecureRandom(), DEFAULT_MAX_ATTEMPTS);
  }

  public PasswordGenerator(SecureRandom random, int maxAttempts) {
    this.random = Objects.requireNonNull(random, "random");
    if (maxAttempts < 1) {
      throw new IllegalArgumentException("maxAttempts must be >= 1");
    }
    this.maxAttempts = maxAttempts;
  }

  public String generate(PasswordPolicy policy) {
    Objects.requireNonNull(policy, "policy");
    return generate(policy, policy.shortestGeneratedLength());
  }

  /**
   * Generates a password of {@code length} characters, which must lie between the policy's minimum and maximum length.
   * For a version 2 policy the length must also be at least the number of required characters and at most
   * {@link PasswordPolicy#longestReachableLength()}.
   *
   * @throws IllegalArgumentException when the length is out of range, or when no password was found within the
   *                                  attempt limit; banned substrings and patterns are not checked against the allowed
   *                                  characters when a policy is built, so a ban that rules out every password ends
   *                                  here
   */
  public String generate(PasswordPolicy policy, int length) {
    Objects.requireNonNull(policy, "policy");
    if (length < policy.minLength() || length > policy.maxLength()) {
      throw new IllegalArgumentException("length must be between the policy's minLength and maxLength");
    }
    if (policy.characterRules() != null) {
      return generateWithCharacterRules(policy, length);
    }
    String charset = PasswordValidator.charsetFor(policy);
    if (charset.isEmpty()) {
      throw new IllegalStateException("policy produced empty charset");
    }

    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      String candidate = randomString(length, charset);
      // Ensure required categories by injecting one of each when required
      candidate = ensureCategories(candidate, policy, charset);
      ValidationResult result = PasswordValidator.validate(candidate, policy);
      if (result.valid()) {
        return candidate;
      }
    }
    throw new IllegalStateException(
      "failed to generate a policy-compliant password after " + maxAttempts + " attempts");
  }

  private String randomString(int length, String charset) {
    StringBuilder sb = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      sb.append(charset.charAt(random.nextInt(charset.length())));
    }
    return sb.toString();
  }

  private String ensureCategories(String candidate, PasswordPolicy policy, String charset) {
    char[] chars = candidate.toCharArray();
    int idx = 0;
    if (policy.requireLower()) {
      chars[idx++ % chars.length] = pick(PasswordValidator.LOWER);
    }
    if (policy.requireUpper()) {
      chars[idx++ % chars.length] = pick(PasswordValidator.UPPER);
    }
    if (policy.requireDigit()) {
      chars[idx++ % chars.length] = pick(PasswordValidator.DIGITS);
    }
    if (policy.requireSymbol()) {
      chars[idx++ % chars.length] = pick(PasswordValidator.SYMBOLS);
    }
    // Reconcile injected characters with the allowed charset before placement and validation.
    for (int i = 0; i < chars.length; i++) {
      if (charset.indexOf(chars[i]) < 0) {
        chars[i] = charset.charAt(random.nextInt(charset.length()));
      }
    }
    return shuffled(chars);
  }

  /**
   * Version 2 policies. The requirement plan picks the characters the password must hold, all from the allowed characters
   * and few enough to fit the length; they go to random positions, and the remaining positions are drawn one by one from
   * the allowed characters, skipping any character that would make a run longer than the policy's limit.
   */
  private String generateWithCharacterRules(PasswordPolicy policy, int length) {
    if (length > policy.longestReachableLength()) {
      throw new IllegalArgumentException("no password of this length can meet the policy's run limit");
    }
    RequirementPlan plan = policy.requirementPlan();
    if (plan.minimumCharacters() > length) {
      throw new IllegalArgumentException("the policy's required characters do not fit in this length");
    }
    String allowed = policy.effectiveAllowedCharacters();
    int limit = policy.maxConsecutive() == null ? Integer.MAX_VALUE : policy.maxConsecutive();
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
      char[] chars = new char[length];
      boolean[] fixed = new boolean[length];
      String required = plan.pick(length, random::nextInt);
      int[] positions = randomPositions(length, required.length());
      for (int i = 0; i < required.length(); i++) {
        chars[positions[i]] = required.charAt(i);
        fixed[positions[i]] = true;
      }
      if (fillFree(chars, fixed, allowed, limit)) {
        String candidate = new String(chars);
        if (PasswordValidator.validate(candidate, policy).valid()) {
          return candidate;
        }
      }
    }
    throw new IllegalStateException(
      "failed to generate a policy-compliant password after " + maxAttempts + " attempts");
  }

  /** {@code count} distinct positions below {@code length}, in random order. */
  private int[] randomPositions(int length, int count) {
    int[] all = new int[length];
    for (int i = 0; i < length; i++) {
      all[i] = i;
    }
    for (int i = 0; i < count; i++) {
      int swap = i + random.nextInt(length - i);
      int current = all[i];
      all[i] = all[swap];
      all[swap] = current;
    }
    return java.util.Arrays.copyOf(all, count);
  }

  /**
   * Fills every free position from left to right with an allowed character that keeps each run within {@code limit},
   * counting the fixed characters on both sides. Returns false when a position has no such character.
   */
  private boolean fillFree(char[] chars, boolean[] fixed, String allowed, int limit) {
    char[] options = new char[allowed.length()];
    for (int i = 0; i < chars.length; i++) {
      if (fixed[i]) {
        continue;
      }
      int count = 0;
      for (int k = 0; k < allowed.length(); k++) {
        char c = allowed.charAt(k);
        if (limit == Integer.MAX_VALUE || runThrough(chars, fixed, i, c) <= limit) {
          options[count++] = c;
        }
      }
      if (count == 0) {
        return false;
      }
      chars[i] = options[random.nextInt(count)];
      fixed[i] = true;
    }
    return true;
  }

  /** Length of the run of {@code c} that placing it at {@code at} would make, counting placed characters only. */
  private static int runThrough(char[] chars, boolean[] placed, int at, char c) {
    int run = 1;
    for (int i = at - 1; i >= 0 && placed[i] && chars[i] == c; i--) {
      run++;
    }
    for (int i = at + 1; i < chars.length && placed[i] && chars[i] == c; i++) {
      run++;
    }
    return run;
  }

  private String shuffled(char[] chars) {
    // Fisher–Yates: bounded draws include the current index; no fixed leading categories.
    for (int i = chars.length - 1; i > 0; i--) {
      int swap = random.nextInt(i + 1);
      char current = chars[i];
      chars[i] = chars[swap];
      chars[swap] = current;
    }
    return new String(chars);
  }

  private char pick(String alphabet) {
    return alphabet.charAt(random.nextInt(alphabet.length()));
  }
}
