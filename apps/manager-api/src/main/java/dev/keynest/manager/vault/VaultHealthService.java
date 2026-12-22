package dev.keynest.manager.vault;

import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import dev.keynest.policy.rules.PasswordRulesException;
import java.util.EnumSet;
import java.util.Set;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.keyring.DataKeyWrapFailure;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.policy.PasswordChecks;
import dev.keynest.manager.policy.ItemPasswordPolicies;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.ValidationResult;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Vault health report (ADR-0028): opens each of one owner's items in memory through the normal read path, checks
 * it against the rules in force now, finds passwords saved on more than one item and adds the metadata findings. It
 * stores nothing: the per-request key, the tags and every plaintext buffer are dropped or zeroed before it returns.
 */
@Service
public class VaultHealthService {

  /** The Overview's "expires soon" window (the same 14 days as the expiry buckets). */
  static final int SOON_DAYS = 14;
  /** Older than this since the password was last set is shown as information only (ADR-0028 §2, D24 question 2). */
  static final int AGE_DAYS = 365;
  private static final String HMAC = "HmacSHA256";
  private static final SecureRandom RANDOM = new SecureRandom();
  /** ADR-0031 §6: kinds whose secrets are compared for reuse; authenticator keys and recovery codes are not. */
  private static final Set<CredentialKind> REUSE_KINDS = EnumSet.of(CredentialKind.LOGIN,
    CredentialKind.BACKUP_PASSPHRASE, CredentialKind.API_TOKEN);

  private final VaultItemRepository items;
  private final VaultAnchor anchor;
  private final VaultService vault;
  private final AccountPasswordPolicyService policies;
  private final ItemPasswordPolicies itemPolicies;
  private final PasswordChecks checks;
  private final Clock clock;

  public VaultHealthService(VaultItemRepository items, VaultAnchor anchor, VaultService vault,
    AccountPasswordPolicyService policies, ItemPasswordPolicies itemPolicies, PasswordChecks checks, Clock clock) {
    this.items = items;
    this.checks = checks;
    this.itemPolicies = itemPolicies;
    this.anchor = anchor;
    this.vault = vault;
    this.policies = policies;
    this.clock = clock;
  }

  /** Why an item could not be checked. The codes are the read path's own, never a guess at the item. */
  public enum UncheckedReason {
    /** The item differs from its owner's rollback anchor, or its anchored row is gone (ADR-0025). */
    VAULT_ITEM_UNAVAILABLE,
    /** The read path refused to open it: below a Seal or AAD floor, a key it cannot use, or an envelope that fails. */
    VAULT_ITEM_UNREADABLE,
    /** The item's kind and policy ID disagree (ADR-0031 §2), so it was not opened. */
    VAULT_ITEM_KIND_MISMATCH
  }

  /** ADR-0031 §6: recovery codes with this many or fewer left are counted as needing attention. */
  static final int FEW_CODES_LEFT = 2;

  @Transactional(readOnly = true)
  public Report check(UserAccount owner) {
    Instant asOf = clock.instant();
    Instant soon = asOf.plus(SOON_DAYS, ChronoUnit.DAYS);
    Instant stale = asOf.minus(AGE_DAYS, ChronoUnit.DAYS);
    AccountPasswordPolicyService.AccountRules account = policies.forItemsRead(owner.getId());
    // ADR-0030 §3: each item is checked against the rules its URL resolves to now, from the site list in force.
    Map<String, ItemPasswordPolicies.ItemRules> byUrl = new HashMap<>();
    // One snapshot of the owner's rows, checked against the anchor without throwing (as the Vault list does).
    Map<UUID, VaultAnchor.Mismatch> mismatched = new HashMap<>();
    List<VaultItem> found = anchor.listing(mismatched, () -> items.findByUserIdOrderByUpdatedAtDesc(owner.getId()));

    List<RuleFailure> failing = new ArrayList<>();
    List<DateFinding> expired = new ArrayList<>(), expiresSoon = new ArrayList<>(), unchanged = new ArrayList<>();
    List<CodesLeft> fewCodesLeft = new ArrayList<>();
    List<ItemRef> tokensWithoutExpiry = new ArrayList<>();
    List<Unchecked> unchecked = new ArrayList<>();
    Map<ByteBuffer, List<ItemRef>> byTag = new LinkedHashMap<>();
    int checked = 0;
    byte[] key = new byte[32];
    RANDOM.nextBytes(key);
    Mac mac;
    try {
      mac = Mac.getInstance(HMAC);
      mac.init(new SecretKeySpec(key, HMAC));
    } catch (GeneralSecurityException unavailable) {
      Arrays.fill(key, (byte) 0);
      throw new IllegalStateException("health check unavailable");
    }
    try {
      for (VaultItem item : found) {
        // ADR-0036 §2 and §5: checked against the anchor above and not reported, unless it differs from the anchor.
        if (item.isDeleted() && !mismatched.containsKey(item.getId()))
          continue;
        if (mismatched.containsKey(item.getId())) {
          unchecked.add(new Unchecked(item.getId(), null, UncheckedReason.VAULT_ITEM_UNAVAILABLE));
          continue;
        }
        if (item.isMetadataUnreadable()) {
          // ADR-0035: details that do not open are never shown, so the item is listed without its label.
          unchecked.add(new Unchecked(item.getId(), null, UncheckedReason.VAULT_ITEM_UNREADABLE));
          continue;
        }
        byte[] plaintext;
        try {
          plaintext = vault.openPasswordBytes(item);
        } catch (VaultItemKindMismatch mismatch) {
          // ADR-0031 §2: listed without its label, as the Vault list withholds it.
          unchecked.add(new Unchecked(item.getId(), null, UncheckedReason.VAULT_ITEM_KIND_MISMATCH));
          continue;
        } catch (DataKeyWrapFailure | IllegalArgumentException | IllegalStateException refused) {
          // Only the read path's own refusals land here: an AAD or Seal floor, a key it cannot use, or an envelope
          // that fails (SealFormatException and SealAuthenticationException are IllegalArgumentExceptions). The Seal
          // reports a missing crypto provider the same way, so such a fault also shows as unreadable. No detail is
          // kept. Anchor differences never reach here: the listing above collected them.
          unchecked.add(new Unchecked(item.getId(), item.getLabel(), UncheckedReason.VAULT_ITEM_UNREADABLE));
          continue;
        }
        CredentialKind kind = CredentialKind.fromWire(item.getKind());
        String link = null;
        byte[] tag = null;
        try {
          // A fault in the rules check or the tag is a server fault and fails the request.
          String secret = new String(plaintext, StandardCharsets.UTF_8);
          Evaluation evaluation = evaluate(kind, item, secret, account, byUrl);
          link = evaluation.rules() == null ? null : evaluation.rules().changePasswordUrl();
          if (!evaluation.result().valid())
            failing.add(new RuleFailure(item.getId(), item.getLabel(), item.getPolicyId(), evaluation.policy().id(),
              evaluation.result().violations(), link));
          if (REUSE_KINDS.contains(kind))
            tag = mac.doFinal(plaintext);
        } finally {
          Arrays.fill(plaintext, (byte) 0);
        }
        checked++;
        if (tag != null)
          byTag.computeIfAbsent(ByteBuffer.wrap(tag), ignored -> new ArrayList<>())
            .add(new ItemRef(item.getId(), item.getLabel(), link));
        if (kind == CredentialKind.RECOVERY_CODES && item.getCodesLeft() != null
          && item.getCodesLeft() <= FEW_CODES_LEFT)
          fewCodesLeft.add(new CodesLeft(item.getId(), item.getLabel(), item.getCodesLeft()));
        if (kind == CredentialKind.API_TOKEN && item.getExpiresAt() == null)
          tokensWithoutExpiry.add(new ItemRef(item.getId(), item.getLabel(), null));
        Instant expiresAt = item.getExpiresAt();
        if (expiresAt != null && !expiresAt.isAfter(asOf))
          expired.add(new DateFinding(item.getId(), item.getLabel(), expiresAt, link));
        else if (expiresAt != null && expiresAt.isBefore(soon))
          expiresSoon.add(new DateFinding(item.getId(), item.getLabel(), expiresAt, link));
        Instant lastChanged = item.getLastRotatedAt() != null ? item.getLastRotatedAt() : item.getCreatedAt();
        if (lastChanged != null && lastChanged.isBefore(stale))
          unchanged.add(new DateFinding(item.getId(), item.getLabel(), lastChanged, link));
      }
    } finally {
      Arrays.fill(key, (byte) 0);
      forget(mac);
    }
    for (UUID missing : anchor.missing(owner.getId(), found.stream().map(VaultItem::getId).toList()))
      unchecked.add(new Unchecked(missing, null, UncheckedReason.VAULT_ITEM_UNAVAILABLE));

    List<ReuseGroup> reused = new ArrayList<>();
    for (List<ItemRef> group : byTag.values())
      if (group.size() > 1)
        reused.add(new ReuseGroup(group));
    for (ByteBuffer tag : byTag.keySet())
      Arrays.fill(tag.array(), (byte) 0);
    byTag.clear();

    List<UUID> attention = new ArrayList<>();
    failing.forEach(finding -> attention.add(finding.id()));
    reused.forEach(group -> group.items().forEach(ref -> attention.add(ref.id())));
    expired.forEach(finding -> attention.add(finding.id()));
    expiresSoon.forEach(finding -> attention.add(finding.id()));
    fewCodesLeft.forEach(finding -> attention.add(finding.id()));
    int needsAttention = (int) attention.stream().distinct().count();
    return new Report(asOf, account.policy().id(), checked, needsAttention, failing, reused, expired, expiresSoon,
      unchanged, unchecked, fewCodesLeft, tokensWithoutExpiry);
  }

  /** The rules an item resolved to, the policy it was checked against and the result. */
  private record Evaluation(ItemPasswordPolicies.ItemRules rules, PasswordPolicy policy, ValidationResult result) {
  }

  /**
   * Checks one opened secret the way the report does: a login against the rules its URL or its own rules resolve to
   * under {@code account} (ADR-0030 §3, ADR-0032 §5), any other kind against its kind's rules (ADR-0031 §6).
   */
  private Evaluation evaluate(CredentialKind kind, VaultItem item, String secret,
    AccountPasswordPolicyService.AccountRules account, Map<String, ItemPasswordPolicies.ItemRules> byUrl) {
    String itemRules = kind == CredentialKind.LOGIN ? VaultItemRules.active(item) : null;
    ItemPasswordPolicies.ItemRules rules = kind != CredentialKind.LOGIN
      ? null
      : itemRules == null
        ? byUrl.computeIfAbsent(String.valueOf(item.getUrl()), ignored -> itemPolicies.resolve(account, item.getUrl()))
        : itemRulesOrUrl(account, item.getUrl(), itemRules, byUrl);
    if (rules != null)
      return new Evaluation(rules, rules.policy(),
        checks.validate(secret, rules.policy(), item.getUsername(), account.policy()));
    PasswordPolicy policy = CredentialKinds.policy(kind);
    if (kind == CredentialKind.BACKUP_PASSPHRASE && !account.policy().bannedSubstrings().isEmpty())
      policy = VaultService.withBlockedStrings(policy, account.policy().bannedSubstrings());
    return new Evaluation(null, policy, CredentialKinds.validate(kind, secret, item.getUsername(), policy));
  }

  /** ADR-0031: kinds whose rules never come from the account, so no draft of the account rules changes them. */
  private static final Set<CredentialKind> OWN_RULES_KINDS = EnumSet.of(CredentialKind.AUTHENTICATOR_KEY,
    CredentialKind.RECOVERY_CODES, CredentialKind.API_TOKEN);

  /**
   * ADR-0039 §1: what saving {@code draft} as the account rules would change, in counts only. Every item is
   * re-resolved under both the saved rules and the draft and checked against each, exactly as the report checks it;
   * nothing is stored and no label, ID, length or password leaves this method.
   */
  @Transactional(readOnly = true)
  public Impact impact(UserAccount owner, AccountPasswordPolicyService.AccountRules draft) {
    AccountPasswordPolicyService.AccountRules saved = policies.forItemsRead(owner.getId());
    Map<String, ItemPasswordPolicies.ItemRules> savedByUrl = new HashMap<>(), draftByUrl = new HashMap<>();
    Map<UUID, VaultAnchor.Mismatch> mismatched = new HashMap<>();
    List<VaultItem> found = anchor.listing(mismatched, () -> items.findByUserIdOrderByUpdatedAtDesc(owner.getId()));
    int checked = 0, failingNow = 0, wouldFail = 0, notAffected = 0, unchecked = 0;
    Map<String, Integer> byReason = new TreeMap<>();
    for (VaultItem item : found) {
      if (item.isDeleted() && !mismatched.containsKey(item.getId()))
        continue;
      if (mismatched.containsKey(item.getId()) || item.isMetadataUnreadable()) {
        unchecked++;
        continue;
      }
      byte[] plaintext;
      try {
        plaintext = vault.openPasswordBytes(item);
      } catch (VaultItemKindMismatch | DataKeyWrapFailure | IllegalArgumentException | IllegalStateException refused) {
        unchecked++;
        continue;
      }
      try {
        CredentialKind kind = CredentialKind.fromWire(item.getKind());
        String secret = new String(plaintext, StandardCharsets.UTF_8);
        Evaluation now = evaluate(kind, item, secret, saved, savedByUrl);
        Evaluation then = evaluate(kind, item, secret, draft, draftByUrl);
        // A login's rules take the account's in; its check also uses the account's common-password list.
        if (OWN_RULES_KINDS.contains(kind) || AccountPasswordPolicyService.sameRules(now.policy(), then.policy())
          && (now.rules() == null || AccountPasswordPolicyService.sameCommonList(saved.policy(), draft.policy())))
          notAffected++;
        if (!now.result().valid())
          failingNow++;
        if (!then.result().valid()) {
          wouldFail++;
          then.result().violations().stream().distinct().forEach(code -> byReason.merge(code, 1, Integer::sum));
        }
      } finally {
        Arrays.fill(plaintext, (byte) 0);
      }
      checked++;
    }
    unchecked += anchor.missing(owner.getId(), found.stream().map(VaultItem::getId).toList()).size();
    return new Impact(checked, failingNow, wouldFail, java.util.Collections.unmodifiableMap(byReason), notAffected,
      unchecked);
  }

  /**
   * The impact preview's answer: counts only (ADR-0039 §1). {@code byReason} counts the draft's failures by violation
   * code, so one item can count under several codes.
   */
  public record Impact(int checkedCount, int failingNowCount, int wouldFailCount, Map<String, Integer> byReason,
    int notAffectedCount, int uncheckedCount) {
  }

  /** The item's own rules where they still apply, else the rules its URL resolves to (ADR-0032 §5). */
  private ItemPasswordPolicies.ItemRules itemRulesOrUrl(AccountPasswordPolicyService.AccountRules account, String url,
    String itemRules, Map<String, ItemPasswordPolicies.ItemRules> byUrl) {
    ItemPasswordPolicies.ItemRules own;
    try {
      own = itemPolicies.resolve(account, url, itemRules);
    } catch (PasswordRulesException unreadable) {
      // A stored string that a later, stricter parser refuses: the URL's rules, as for rules that no longer apply.
      own = null;
    }
    return own != null && own.itemRulesApply()
      ? own
      : byUrl.computeIfAbsent(String.valueOf(url), ignored -> itemPolicies.resolve(account, url));
  }

  /** Re-keys the MAC with zeros, so its internal state no longer holds the request key. */
  private static void forget(Mac mac) {
    try {
      mac.init(new SecretKeySpec(new byte[32], HMAC));
    } catch (GeneralSecurityException ignored) {
      // Nothing more to clear; the key array itself is already zeroed.
    }
  }

  /**
   * The report. Item IDs, labels, policy IDs, violation codes, metadata dates and change-password links built from each item's own host or the site list only: never a password, a tag, a
   * length or a character count.
   *
   * @param policyId       the account's own policy; an item with site rules is checked against its site's rules
   *                       instead (ADR-0030 §3), named in {@link RuleFailure#checkedAgainstPolicyId}
   * @param checkedCount   items opened and checked
   * @param attentionCount distinct items with a finding that needs attention (age is information only)
   */
  public record Report(Instant asOf, String policyId, int checkedCount, int attentionCount,
    List<RuleFailure> failsCurrentRules, List<ReuseGroup> reused, List<DateFinding> expired,
    List<DateFinding> expiresSoon, List<DateFinding> notChangedInOverAYear, List<Unchecked> unchecked,
    List<CodesLeft> fewRecoveryCodesLeft, List<ItemRef> tokensWithoutExpiry) {
    public Report {
      fewRecoveryCodesLeft = List.copyOf(fewRecoveryCodesLeft);
      tokensWithoutExpiry = List.copyOf(tokensWithoutExpiry);
      failsCurrentRules = List.copyOf(failsCurrentRules);
      reused = List.copyOf(reused);
      expired = List.copyOf(expired);
      expiresSoon = List.copyOf(expiresSoon);
      notChangedInOverAYear = List.copyOf(notChangedInOverAYear);
      unchecked = List.copyOf(unchecked);
    }
  }

  /**
   * {@code savedUnderPolicyId} is provenance beside the verdict (IDEA-007), not the reason it fails;
   * {@code checkedAgainstPolicyId} names the rules the password was checked against now: the account's, or the item
   * site's from the site list in force (ADR-0030 §3), or the item's own rules (ADR-0032 §5, a {@code keynest.page.}
   * ID). {@code changePasswordUrl} is the item's change-password link, or
   * {@code null} (ADR-0030 §4).
   */
  public record RuleFailure(UUID id, String label, String savedUnderPolicyId, String checkedAgainstPolicyId,
    List<String> violations, String changePasswordUrl) {
    public RuleFailure {
      violations = List.copyOf(violations);
    }
  }

  public record ReuseGroup(List<ItemRef> items) {
    public ReuseGroup {
      items = List.copyOf(items);
    }
  }

  /** {@code changePasswordUrl} is the item's change-password link, or {@code null} (ADR-0030 §4). */
  public record ItemRef(UUID id, String label, String changePasswordUrl) {
  }

  /** {@code changePasswordUrl} is the item's change-password link, or {@code null} (ADR-0030 §4). */
  public record DateFinding(UUID id, String label, Instant at, String changePasswordUrl) {
  }

  /**
   * ADR-0031 §6: recovery codes with {@value #FEW_CODES_LEFT} or fewer left, from the stored count alone (needs
   * attention).
   */
  public record CodesLeft(UUID id, String label, int codesLeft) {
  }

  /** {@code label} is withheld for an item that differs from the anchor, as the Vault list withholds it. */
  public record Unchecked(UUID id, String label, UncheckedReason reason) {
  }
}
