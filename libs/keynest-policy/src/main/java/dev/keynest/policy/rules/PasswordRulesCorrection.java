package dev.keynest.policy.rules;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Adds what a website said when it refused a password to the rules Keynest used for it (ADR-0046 §3). A refusal that
 * names a rule means the rules were too loose, so a correction only narrows them. Where the two can't both be true, the
 * website's error wins, and the result says which old rules gave way.
 */
public final class PasswordRulesCorrection {
  private static final CharacterSet PUNCTUATION = CharacterSet.of(List.of(), "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~");
  private static final String SPACE = " ";

  private PasswordRulesCorrection() {
  }

  /** What had to give way in the old rules. */
  public enum GaveWay {
    /** The old shortest or longest length contradicts the error's. */
    LENGTH,
    /** The old rules and the error allow no character in common. */
    CHARACTERS,
    /** Both allow symbols, but not one in common. */
    SYMBOLS,
    /** The error requires a kind of character that the old rules don't allow. */
    NOW_ALLOWED,
    /** The old rules require a kind of character that no allowed character can meet any more. */
    REQUIRED,
    /** No password could meet both, so only the error's rules are left. */
    ALL
  }

  /**
   * The corrected rules.
   *
   * @param rules   the rules, without required groups that another one covers, so that they read back the same
   * @param gaveWay what gave way in the old rules; empty when the result only narrows them
   */
  public record Corrected(PasswordRules rules, Set<GaveWay> gaveWay) {
    public Corrected {
      Objects.requireNonNull(rules, "rules");
      gaveWay = Set.copyOf(gaveWay);
    }
  }

  /**
   * The rules a correction of an item without rules of its own starts from: the account's character sets, which an
   * item's rules would otherwise replace (ADR-0046 §3). The other account rules still apply to the result.
   */
  public static PasswordRules startingFrom(PasswordPolicy account) {
    CharacterRules sets = account.characterRules();
    return sets == null
      ? new PasswordRules(CharacterSet.asciiPrintable(), List.of(), null, null, null)
      : new PasswordRules(sets.allowed(), sets.required(), null, null, null);
  }

  /**
   * Adds the rules that an error states to the current ones.
   *
   * @param current the rules in use
   * @param error   the error's own rules
   * @param account the account policy the result is used with, to tell whether any password can meet it
   * @throws IllegalArgumentException when no password can meet the error's rules together with the account's
   */
  public static Corrected correct(PasswordRules current, PasswordRules error, PasswordPolicy account) {
    Objects.requireNonNull(current, "current");
    Objects.requireNonNull(error, "error");
    Objects.requireNonNull(account, "account");
    try {
      return usable(withoutNewSpace(current, merge(current, error)), account);
    } catch (IllegalArgumentException impossible) {
      PasswordRules any = new PasswordRules(CharacterSet.asciiPrintable(), List.of(), null, null, null);
      PasswordRules alone = withoutNewSpace(current, merge(any, error)).rules();
      return usable(new Corrected(alone, EnumSet.of(GaveWay.ALL)), account);
    }
  }

  private static Corrected usable(Corrected corrected, PasswordPolicy account) {
    corrected.rules().toPolicy("keynest.correction", account);
    return corrected;
  }

  private static Corrected merge(PasswordRules current, PasswordRules error) {
    Set<GaveWay> gaveWay = EnumSet.noneOf(GaveWay.class);
    CharacterSet allowed = current.allowed().intersect(error.allowed());
    if (allowed == null || onlySpaceLeft(allowed, current.allowed())) {
      allowed = error.allowed();
      gaveWay.add(GaveWay.CHARACTERS);
    } else {
      CharacterSet before = current.allowed().intersect(PUNCTUATION);
      CharacterSet stated = error.allowed().intersect(PUNCTUATION);
      if (before != null && stated != null && before.intersect(stated) == null) {
        allowed = allowed.union(stated);
        gaveWay.add(GaveWay.SYMBOLS);
      }
    }

    // Required groups are cut to the allowed characters first: PasswordRules allows every required character, so a
    // forbidden symbol left in a group would come back.
    List<CharacterSet> required = new ArrayList<>();
    for (CharacterSet stated : error.required()) {
      CharacterSet group = withoutSpace(stated);
      CharacterSet left = group.intersect(allowed);
      if (left == null) {
        allowed = allowed.union(group);
        left = group;
        gaveWay.add(GaveWay.NOW_ALLOWED);
      }
      required.add(left);
    }
    for (CharacterSet group : current.required()) {
      CharacterSet left = group.intersect(allowed);
      if (left == null || onlySpaceLeft(left, group)) {
        gaveWay.add(GaveWay.REQUIRED);
      } else {
        required.add(left);
      }
    }

    Integer min = larger(current.minLength(), error.minLength());
    Integer max = smaller(current.maxLength(), error.maxLength());
    if (min != null && max != null && min > max) {
      min = error.minLength();
      max = error.maxLength();
      gaveWay.add(GaveWay.LENGTH);
    }
    return new Corrected(new PasswordRules(allowed, PasswordRulesWriter.withoutImpliedGroups(required), min, max,
      smaller(current.maxConsecutive(), error.maxConsecutive())), gaveWay);
  }

  /** A correction never allows a space that the old rules didn't: the class {@code special} holds one unasked. */
  private static Corrected withoutNewSpace(PasswordRules current, Corrected corrected) {
    PasswordRules rules = corrected.rules();
    CharacterSet allowed = rules.allowed().without(SPACE);
    if (current.allowed().contains(' ') || !rules.allowed().contains(' ') || allowed == null) {
      return corrected;
    }
    List<CharacterSet> required = rules.required().stream().map(PasswordRulesCorrection::withoutSpace).toList();
    return new Corrected(new PasswordRules(allowed, PasswordRulesWriter.withoutImpliedGroups(required),
      rules.minLength(), rules.maxLength(), rules.maxConsecutive()), corrected.gaveWay());
  }

  /** The group without the space, unless the space is all it holds. */
  private static CharacterSet withoutSpace(CharacterSet group) {
    CharacterSet left = group.without(SPACE);
    return left == null ? group : left;
  }

  private static boolean onlySpaceLeft(CharacterSet left, CharacterSet before) {
    return SPACE.equals(left.characters()) && !SPACE.equals(before.characters());
  }

  private static Integer larger(Integer a, Integer b) {
    return a == null ? b : b == null ? a : Integer.valueOf(Math.max(a, b));
  }

  private static Integer smaller(Integer a, Integer b) {
    return a == null ? b : b == null ? a : Integer.valueOf(Math.min(a, b));
  }
}
