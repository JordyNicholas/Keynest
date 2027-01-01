package dev.keynest.manager.policy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesCorrection;
import dev.keynest.policy.rules.PasswordRulesException;
import dev.keynest.policy.rules.PasswordRulesParser;
import dev.keynest.policy.rules.PasswordRulesWriter;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * ADR-0046 §3: adds what a website said when it refused a password to an item's own rules. It uses no AI, reads only the
 * owner's account rules and stores nothing; the owner applies the result with a new password, as any item rules.
 */
@Service
public class ItemRulesCorrectionService {
  /** The fields say nothing that can narrow the rules. */
  public static final String NOTHING_STATED = "item_rules.nothing_stated";
  /** The fields contradict each other, such as a shortest length above the longest. */
  public static final String CONTRADICTS = "item_rules.contradicts";
  /** The owner turned websites' own rules off, so an item's own rules don't apply either (ADR-0032 §4). */
  public static final String SWITCHED_OFF = "item_rules.switched_off";
  /** No password can meet the error's rules together with the account's. */
  public static final String CANNOT_APPLY = "item_rules.cannot_apply";

  private final AccountPasswordPolicyService policies;

  public ItemRulesCorrectionService(AccountPasswordPolicyService policies) {
    this.policies = policies;
  }

  /**
   * @param itemRules the item's own rules as its form has them, through {@link ItemRulesText#normalize}, or
   *                  {@code null} when it has none
   * @param stated    what the website said
   * @throws PasswordRulesException   when {@code itemRules} doesn't parse
   * @throws IllegalArgumentException with one of this class's codes
   */
  public Correction correct(UUID owner, String itemRules, StatedRules stated) {
    AccountPasswordPolicyService.AccountRules rulesOfAccount = policies.forItemsRead(owner);
    if (!rulesOfAccount.siteRules())
      throw new IllegalArgumentException(SWITCHED_OFF);
    PasswordPolicy account = rulesOfAccount.policy();
    PasswordRules current = itemRules == null
      ? PasswordRulesCorrection.startingFrom(account)
      : PasswordRulesParser.parse(itemRules).rules();
    if (stated.saysNothing())
      throw new IllegalArgumentException(NOTHING_STATED);
    String error = CheckedRules.canonical(stated.toRules());
    if (error == null)
      throw new IllegalArgumentException(CONTRADICTS);
    PasswordRulesCorrection.Corrected corrected;
    try {
      corrected = PasswordRulesCorrection.correct(current, PasswordRulesParser.parse(error).rules(), account);
    } catch (IllegalArgumentException impossible) {
      throw new IllegalArgumentException(CANNOT_APPLY);
    }
    String rules = CheckedRules.canonical(PasswordRulesWriter.write(corrected.rules()));
    if (rules == null || rules.length() > ItemRulesText.MAX_LENGTH)
      throw new IllegalArgumentException(CANNOT_APPLY);
    PasswordRules.Converted after = corrected.rules().toPolicy(ItemRulesText.policyId(rules), account);
    if (!CheckedRules.policyAccepted(after.policy()))
      throw new IllegalArgumentException(CANNOT_APPLY);
    PasswordRules before = inForce(itemRules == null ? account : withItemRules(current, itemRules, account), current);
    PasswordRules then = inForce(after.policy(), corrected.rules());
    return new Correction(rules, !sameRules(before, then) || !corrected.gaveWay().isEmpty(),
      corrected.gaveWay().stream().sorted().toList(), Shape.of(corrected.rules()), Shape.of(before), Shape.of(then),
      after.notKept());
  }

  /** Whether two rules ask for the same, in whatever order they name the required kinds. */
  private static boolean sameRules(PasswordRules one, PasswordRules other) {
    return Objects.equals(one.minLength(), other.minLength()) && Objects.equals(one.maxLength(), other.maxLength())
      && Objects.equals(one.maxConsecutive(), other.maxConsecutive()) && one.allowed().equals(other.allowed())
      && Set.copyOf(one.required()).equals(Set.copyOf(other.required()));
  }

  /** The policy an item under these rules has now: the account's when no password can meet both, as on a save. */
  private static PasswordPolicy withItemRules(PasswordRules rules, String text, PasswordPolicy account) {
    try {
      return rules.toPolicy(ItemRulesText.policyId(text), account).policy();
    } catch (IllegalArgumentException impossible) {
      return account;
    }
  }

  /**
   * What a policy comes to for a password that Keynest makes, so that two policies written differently compare as equal:
   * printable characters only, without the excluded ones, and each required kind once. A policy with more required
   * kinds than that form can say falls back to the item's rules alone.
   */
  private static PasswordRules inForce(PasswordPolicy policy, PasswordRules item) {
    try {
      return PasswordRulesParser.parse(PasswordRulesWriter.write(policy).rules()).rules();
    } catch (IllegalArgumentException tooManyGroups) {
      return item;
    }
  }

  /**
   * The answer.
   *
   * @param rules   the corrected rules as Keynest's own Password Rules string
   * @param changed whether they change anything for this item
   * @param gaveWay what had to give way in the old rules
   * @param item    the corrected rules by themselves, for testing the refused password in the browser
   * @param before  what applies to the item now, account rules included
   * @param after   what would apply with the corrected rules, account rules included
   * @param notKept account rules that give way to the corrected ones, as in a site rules lookup
   */
  public record Correction(String rules, boolean changed, List<PasswordRulesCorrection.GaveWay> gaveWay, Shape item,
    Shape before, Shape after, List<String> notKept) {
    public Correction {
      gaveWay = List.copyOf(gaveWay);
      notKept = List.copyOf(notKept);
    }
  }

  /** Rules in the parts the page shows; a part that says nothing is {@code null}. */
  public record Shape(Integer minLength, Integer maxLength, AccountPasswordPolicyService.CharacterSets characterSets,
    Integer maxConsecutive) {
    static Shape of(PasswordRules rules) {
      return new Shape(rules.minLength(), rules.maxLength(),
        AccountPasswordPolicyService.CharacterSets.from(new CharacterRules(rules.allowed(), rules.required())),
        rules.maxConsecutive());
    }
  }
}
