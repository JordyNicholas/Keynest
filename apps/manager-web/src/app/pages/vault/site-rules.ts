import { ruleChanges } from '../account/rule-changes';
import { BuiltInPolicy } from '../tools/built-in-policy';
import { minPasswordLength } from '../tools/password-options';

/**
 * POST /vault/site-rules (ADR-0030 §3, §4, §7): the rules a Vault item with this URL is generated and saved under, and
 * its change-password link. The server finds them from the URL and its own pinned site list.
 */
export type SiteRulesLookup = {
  host: string | null;
  site: { domain: string; rules: string; dataset: string } | null;
  /** With `itemRules` in the request (ADR-0032 §7) also ITEM_RULES, LISTED_SITE_WINS or NO_HTTPS_ADDRESS. */
  status: 'NOT_LISTED' | 'SWITCHED_OFF' | 'APPLIED' | 'CANNOT_APPLY' | 'ITEM_RULES' | 'LISTED_SITE_WINS' | 'NO_HTTPS_ADDRESS';
  policy: BuiltInPolicy;
  accountPolicy: BuiltInPolicy;
  notKept: string[];
  changePasswordUrl: string | null;
};

/** The differences from the account rules, one line per field, when the site's or the item's own rules apply. */
export function siteRulesDifferences(lookup: SiteRulesLookup): string[] {
  return lookup.status === 'APPLIED' || lookup.status === 'ITEM_RULES' || lookup.status === 'LISTED_SITE_WINS'
    ? ruleChanges(lookup.accountPolicy.rules, lookup.policy.rules)
    : [];
}

/** The browser generator makes passwords of 8 to 128 characters; a few sites allow fewer. */
export function browserCanGenerate(rules: BuiltInPolicy['rules']): boolean {
  return rules.maxLength >= minPasswordLength;
}

/**
 * The change-password link to show, or null. The server only gives https links; this check keeps any other value
 * off the page whatever it receives.
 */
export function changePasswordLink(lookup: Pick<SiteRulesLookup, 'changePasswordUrl'> | null | undefined): string | null {
  const url = lookup?.changePasswordUrl;
  if (!url) return null;
  try {
    return new URL(url).protocol === 'https:' ? url : null;
  } catch {
    return null;
  }
}
