package dev.keynest.policy.rules;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.IntPredicate;

/**
 * What a Password Rules string says (ADR-0030 §2), in canonical form: {@code allowed} already holds every required
 * character, required groups are de-duplicated, and a missing length or run limit is {@code null}.
 *
 * @param allowed        characters a password may use
 * @param required       groups; each needs at least one character
 * @param minLength      shortest length, or {@code null}
 * @param maxLength      longest length, or {@code null}
 * @param maxConsecutive longest run of one identical character, or {@code null}
 */
public record PasswordRules(CharacterSet allowed, List<CharacterSet> required, Integer minLength, Integer maxLength,
  Integer maxConsecutive) {

  public PasswordRules {
    Objects.requireNonNull(allowed, "allowed");
    List<CharacterSet> groups = List.copyOf(new LinkedHashSet<>(required == null ? List.of() : required));
    for (CharacterSet group : groups) {
      allowed = allowed.union(group);
    }
    required = groups;
    if (groups.size() > CharacterRules.MAX_REQUIRED_GROUPS) {
      throw new IllegalArgumentException("at most " + CharacterRules.MAX_REQUIRED_GROUPS + " required groups");
    }
    checkLength(minLength, "minLength");
    checkLength(maxLength, "maxLength");
    if (minLength != null && maxLength != null && minLength > maxLength) {
      throw new IllegalArgumentException("minLength must not exceed maxLength");
    }
    if (maxConsecutive != null
      && (maxConsecutive < PasswordPolicy.MIN_MAX_CONSECUTIVE || maxConsecutive > PasswordPolicy.MAX_MAX_CONSECUTIVE)) {
      throw new IllegalArgumentException("maxConsecutive must be between " + PasswordPolicy.MIN_MAX_CONSECUTIVE
        + " and " + PasswordPolicy.MAX_MAX_CONSECUTIVE);
    }
  }

  private static void checkLength(Integer value, String name) {
    if (value != null && (value < 1 || value > PasswordRulesParser.MAX_LENGTH_VALUE)) {
      throw new IllegalArgumentException(name + " must be between 1 and " + PasswordRulesParser.MAX_LENGTH_VALUE);
    }
  }

  /** Account rules that a site policy built by {@link #toPolicy} can keep, by policy field name. */
  public static final List<String> ACCOUNT_FIELDS = List.of("minLength", "maxLength", "requireUpper", "requireLower",
    "requireDigit", "requireSymbol", "minCategories", "excludeAmbiguous", "forbidWhitespace", "maxConsecutive",
    "characterSets", "forbidUsernameSubstring", "maxAgeDays", "bannedSubstrings", "bannedRegexes");

  private static final String[] TYPE_FLAGS = {"requireUpper", "requireLower", "requireDigit", "requireSymbol"};
  private static final List<IntPredicate> TYPES = List.of(Character::isUpperCase, Character::isLowerCase,
    Character::isDigit, c -> !Character.isLetterOrDigit(c) && !Character.isWhitespace(c));

  /**
   * A version 2 policy that applies these rules and keeps every rule of {@code account} that does not conflict with
   * them. The account's character-type flags and category count stay where the site allows that type; the account's
   * length applies where it fits inside the site's limits; the stricter run limit applies where a password can still
   * meet it; ambiguous-character and whitespace exclusion stay where the site's required groups can still be met
   * without those characters. The account's own character sets always give way to the site's. A field kept only in
   * part, such as a minimum length cut down to the site's maximum, is listed in both {@code fromAccount} and
   * {@code notKept}.
   *
   * @param id      policy ID of the result
   * @param account the account policy the result builds on
   * @return the policy, the account fields it kept and the account fields that gave way to the site
   * @throws IllegalArgumentException when no password can meet these rules
   */
  public Converted toPolicy(String id, PasswordPolicy account) {
    Objects.requireNonNull(account, "account");
    List<String> fromAccount = new ArrayList<>();
    List<String> notKept = new ArrayList<>();
    int max;
    if (maxLength != null) {
      max = maxLength;
      if (account.maxLength() < maxLength && account.maxLength() >= (minLength == null ? 1 : minLength)) {
        max = account.maxLength();
        fromAccount.add("maxLength");
      }
    } else if (minLength == null || account.maxLength() >= minLength) {
      max = account.maxLength();
      fromAccount.add("maxLength");
    } else {
      max = minLength;
      notKept.add("maxLength");
    }
    if (maxLength != null && account.maxLength() < maxLength && !fromAccount.contains("maxLength")) {
      notKept.add("maxLength");
    }
    int min = minLength == null ? 1 : minLength;
    int accountMin = Math.min(account.minLength(), max);
    if (accountMin > min) {
      min = accountMin;
      fromAccount.add("minLength");
    }
    if (account.minLength() > max) {
      notKept.add("minLength");
    }
    PasswordPolicy.Builder builder = PasswordPolicy.builder().id(id).minLength(min).maxLength(max)
      .characterRules(new CharacterRules(allowed, required)).forbidUsernameSubstring(account.forbidUsernameSubstring())
      .maxAgeDays(account.maxAgeDays()).bannedSubstrings(account.bannedSubstrings())
      .bannedRegexes(account.bannedRegexes());
    if (account.forbidUsernameSubstring()) {
      fromAccount.add("forbidUsernameSubstring");
    }
    if (account.maxAgeDays() != null) {
      fromAccount.add("maxAgeDays");
    }
    if (!account.bannedSubstrings().isEmpty()) {
      fromAccount.add("bannedSubstrings");
    }
    if (!account.bannedRegexes().isEmpty()) {
      fromAccount.add("bannedRegexes");
    }
    if (account.characterRules() != null) {
      notKept.add("characterSets");
    }
    Integer accountRun = account.maxConsecutive();
    if (accountRun != null && (maxConsecutive == null || accountRun < maxConsecutive)) {
      List<String> kept = new ArrayList<>(fromAccount);
      kept.add("maxConsecutive");
      Converted converted = withTypeRules(builder.maxConsecutive(accountRun), account, kept, notKept, null);
      if (converted != null) {
        return converted;
      }
      notKept.add("maxConsecutive");
    }
    IllegalArgumentException[] failure = new IllegalArgumentException[1];
    Converted converted = withTypeRules(builder.maxConsecutive(maxConsecutive), account, fromAccount, notKept, failure);
    if (converted == null) {
      throw failure[0];
    }
    return converted;
  }

  private Converted withTypeRules(PasswordPolicy.Builder builder, PasswordPolicy account, List<String> fromAccount,
    List<String> notKept, IllegalArgumentException[] failure) {
    boolean[] accountTypes = {account.requireUpper(), account.requireLower(), account.requireDigit(),
      account.requireSymbol()};
    // Try the strictest combination first: account type rules, then ambiguous-character and whitespace exclusion.
    boolean[][] tries = {{true, account.excludeAmbiguous(), account.forbidWhitespace()},
      {true, false, account.forbidWhitespace()}, {true, account.excludeAmbiguous(), false}, {true, false, false},
      {false, account.excludeAmbiguous(), account.forbidWhitespace()}, {false, false, account.forbidWhitespace()},
      {false, account.excludeAmbiguous(), false}, {false, false, false}};
    IllegalArgumentException last = null;
    for (boolean[] attempt : tries) {
      String usable = usableCharacters(attempt[1], attempt[2]);
      boolean[] keep = new boolean[TYPES.size()];
      int present = 0;
      for (int t = 0; t < TYPES.size(); t++) {
        boolean has = usable.chars().anyMatch(TYPES.get(t));
        present += has ? 1 : 0;
        keep[t] = attempt[0] && accountTypes[t] && has;
      }
      int categories = attempt[0] ? Math.min(account.minCategories(), present) : 0;
      try {
        PasswordPolicy policy = builder.requireUpper(keep[0]).requireLower(keep[1]).requireDigit(keep[2])
          .requireSymbol(keep[3]).minCategories(categories).excludeAmbiguous(attempt[1]).forbidWhitespace(attempt[2])
          .build();
        List<String> kept = new ArrayList<>(fromAccount);
        List<String> dropped = new ArrayList<>(notKept);
        for (int t = 0; t < TYPE_FLAGS.length; t++) {
          if (keep[t]) {
            kept.add(TYPE_FLAGS[t]);
          } else if (accountTypes[t]) {
            dropped.add(TYPE_FLAGS[t]);
          }
        }
        if (categories > 0) {
          kept.add("minCategories");
        }
        if (categories < account.minCategories()) {
          dropped.add("minCategories");
        }
        recordFlag(account.excludeAmbiguous(), attempt[1], "excludeAmbiguous", kept, dropped);
        recordFlag(account.forbidWhitespace(), attempt[2], "forbidWhitespace", kept, dropped);
        return new Converted(policy, kept, dropped);
      } catch (IllegalArgumentException e) {
        last = e;
      }
    }
    if (failure != null) {
      failure[0] = last;
    }
    return null;
  }

  private String usableCharacters(boolean excludeAmbiguous, boolean forbidWhitespace) {
    StringBuilder usable = new StringBuilder();
    for (char c : allowed.characters().toCharArray()) {
      if (excludeAmbiguous && PasswordValidator.AMBIGUOUS.indexOf(c) >= 0) {
        continue;
      }
      if (forbidWhitespace && Character.isWhitespace(c)) {
        continue;
      }
      usable.append(c);
    }
    return usable.toString();
  }

  private static void recordFlag(boolean inAccount, boolean used, String name, List<String> kept,
    List<String> dropped) {
    if (used) {
      kept.add(name);
    } else if (inAccount) {
      dropped.add(name);
    }
  }

  /**
   * A policy built from Password Rules.
   *
   * @param policy      the policy
   * @param fromAccount names of the fields taken from the account policy (see {@link #ACCOUNT_FIELDS})
   * @param notKept     names of account fields that gave way to the site's rules, so the difference can be shown
   */
  public record Converted(PasswordPolicy policy, List<String> fromAccount, List<String> notKept) {

    public Converted {
      Objects.requireNonNull(policy, "policy");
      fromAccount = List.copyOf(fromAccount);
      notKept = List.copyOf(notKept);
    }
  }
}
