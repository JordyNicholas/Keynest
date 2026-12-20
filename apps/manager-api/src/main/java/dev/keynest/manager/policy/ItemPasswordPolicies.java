package dev.keynest.manager.policy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import java.util.List;
import org.springframework.stereotype.Service;

/**
 * Finds the rules a Vault item's password is generated, checked and saved under (ADR-0030 §3). The site's published
 * rules come only from the item's URL and the pinned copy, never from a request: with site rules on and the site in the
 * copy, they replace the account rules for that item, and the account rules that do not conflict with them still
 * apply. An item's own rules, confirmed by the owner (ADR-0032 §4), apply only to an {@code https} item whose site is
 * not in the copy while site rules are on. Everything else uses the account rules.
 */
@Service
public class ItemPasswordPolicies {
  private final SiteRulesCatalog catalog;

  public ItemPasswordPolicies(SiteRulesCatalog catalog) {
    this.catalog = catalog;
  }

  /** The rules for an item with this URL, given the account's own rules and its site rules switch. */
  public ItemRules resolve(AccountPasswordPolicyService.AccountRules account, String url) {
    SiteRulesCatalog.Site site = catalog.find(url).orElse(null);
    String changePasswordUrl = catalog.changePasswordUrl(url);
    if (site == null) {
      return new ItemRules(account.policy(), null, Status.NOT_LISTED, List.of(), changePasswordUrl);
    }
    if (!account.siteRules()) {
      return new ItemRules(account.policy(), site, Status.SWITCHED_OFF, List.of(), changePasswordUrl);
    }
    try {
      PasswordRules.Converted converted = site.rules().toPolicy(catalog.policyId(site), account.policy());
      return new ItemRules(converted.policy(), site, Status.APPLIED, converted.notKept(), changePasswordUrl);
    } catch (IllegalArgumentException impossible) {
      // No password could meet the site's rules together with what the account adds; the account rules stay.
      return new ItemRules(account.policy(), site, Status.CANNOT_APPLY, List.of(), changePasswordUrl);
    }
  }

  /**
   * The rules for an item with this URL and, when {@code itemRules} is not {@code null}, the owner's own rules for it
   * (ADR-0032 §4). They apply ({@link Status#ITEM_RULES}) only when the URL has an {@code https} host that is not in the
   * copy and site rules are on; otherwise the status says why not and the rules are those {@link #resolve(
   * AccountPasswordPolicyService.AccountRules, String)} finds.
   *
   * @param itemRules a string already passed through {@link ItemRulesText#normalize}
   * @throws dev.keynest.policy.rules.PasswordRulesException when the string does not parse
   */
  public ItemRules resolve(AccountPasswordPolicyService.AccountRules account, String url, String itemRules) {
    ItemRules base = resolve(account, url);
    if (itemRules == null)
      return base;
    Status refused;
    if (base.site() != null && account.siteRules())
      refused = Status.LISTED_SITE_WINS;
    else if (!account.siteRules())
      refused = Status.SWITCHED_OFF;
    else if (SiteRulesCatalog.httpsHost(url) == null)
      refused = Status.NO_HTTPS_ADDRESS;
    else
      refused = null;
    PasswordRules parsed = PasswordRulesParser.parse(itemRules).rules();
    if (refused != null)
      return new ItemRules(base.policy(), base.site(), refused, base.notKept(), base.changePasswordUrl());
    try {
      PasswordRules.Converted converted = parsed.toPolicy(ItemRulesText.policyId(itemRules), account.policy());
      return new ItemRules(converted.policy(), null, Status.ITEM_RULES, converted.notKept(), base.changePasswordUrl());
    } catch (IllegalArgumentException impossible) {
      return new ItemRules(account.policy(), null, Status.CANNOT_APPLY, List.of(), base.changePasswordUrl());
    }
  }

  /** How the site's rules relate to the item. */
  public enum Status {
    /** The item's site is not in the copy, or the URL has no {@code https} host: the account rules apply. */
    NOT_LISTED,
    /** The owner turned site rules off: the account rules apply. */
    SWITCHED_OFF,
    /** The site's rules apply. */
    APPLIED,
    /**
     * The site's rules, or the item's own rules, cannot be met together with the account's: the account rules apply.
     */
    CANNOT_APPLY,
    /** ADR-0032 §4: the item's own rules apply. */
    ITEM_RULES,
    /** ADR-0032 §4: the item's own rules were offered, but its site is in the copy and the copy's rules apply. */
    LISTED_SITE_WINS,
    /** ADR-0032 §4: the item's own rules were offered for a URL with no {@code https} host: the account rules apply. */
    NO_HTTPS_ADDRESS
  }

  /**
   * The resolved rules. {@code site} is the listed site, if any, whether or not its rules apply; {@code notKept} names
   * the account fields that gave way to the site; {@code changePasswordUrl} is {@code null} when the item has no link.
   */
  public record ItemRules(PasswordPolicy policy, SiteRulesCatalog.Site site, Status status, List<String> notKept,
    String changePasswordUrl) {
    public ItemRules {
      notKept = List.copyOf(notKept);
    }

    public boolean siteRulesApply() {
      return status == Status.APPLIED;
    }

    /** Whether the item's own rules apply (ADR-0032 §4). */
    public boolean itemRulesApply() {
      return status == Status.ITEM_RULES;
    }
  }
}
