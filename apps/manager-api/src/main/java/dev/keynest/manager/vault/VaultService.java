package dev.keynest.manager.vault;

import dev.keynest.generate.PasswordGenerator;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.VaultFloors;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.limits.RateLimitWindows;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.policy.PasswordChecks;
import dev.keynest.manager.policy.ItemPasswordPolicies;
import dev.keynest.manager.policy.ItemRulesText;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.ValidationResult;
import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import dev.keynest.policy.rules.PasswordRulesException;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealFormat;
import dev.keynest.seal.SealFormatException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Service
public class VaultService {

  private static final Instant MAX_CALENDAR_EXPIRY = Instant.parse("+10000-01-02T00:00:00Z");
  private final VaultItemRepository items;
  private final AccountPasswordPolicyService accountPolicies;
  private final ItemPasswordPolicies itemPolicies;
  private final PasswordChecks checks;
  private final PasswordGenerator passwordGenerator;
  private final KeynestSeal seal;
  private final VaultKeys keys;
  private final boolean writeSealV2;
  private final VaultFloors floors;
  private final UserAccountRepository users;
  private final VaultAnchor anchor;
  private final PasswordHashingService hashing;
  private final RateLimitWindows windows;
  private final RateLimitProperties rateLimits;
  private final VaultMetadataSeal metadata;
  private final VaultMetadataQueries queries;

  public VaultService(VaultItemRepository items, PasswordGenerator passwordGenerator, KeynestSeal seal,
    VaultKeyProperties vaultKeyProperties, VaultKeys keys, AccountPasswordPolicyService accountPolicies,
    UserAccountRepository users, VaultAnchor anchor, ItemPasswordPolicies itemPolicies, PasswordChecks checks,
    PasswordHashingService hashing, RateLimitWindows windows, RateLimitProperties rateLimits, VaultFloors floors,
    VaultMetadataSeal metadata, VaultMetadataQueries queries) {
    this.metadata = metadata;
    this.queries = queries;
    this.floors = floors;
    this.items = items;
    this.hashing = hashing;
    this.windows = windows;
    this.rateLimits = rateLimits;
    this.checks = checks;
    this.itemPolicies = itemPolicies;
    this.anchor = anchor;
    this.users = users;
    this.accountPolicies = accountPolicies;
    this.passwordGenerator = passwordGenerator;
    this.seal = seal;
    // ADR-0026 §1 and §4: the key for each item, from the keyring or from keynest.vault.key-hex when it is off.
    this.keys = keys;
    this.writeSealV2 = vaultKeyProperties.getSealFormat() == VaultKeyProperties.SealWriteFormat.V2;
    // ADR-0024 format floor: with v2, v1 envelopes are refused on every read path (reveal, export, restore, duplicates).
    // The floors are the operator's settings, or raised by Manager itself once no row is below them (ADR-0033 T05).
  }

  @Transactional(readOnly = true)
  public List<VaultItemView> list(UserAccount user) {
    // ADR-0025: an item that differs from the anchor, or an anchored item whose row is gone, is listed as unavailable,
    // never with its details and never hidden.
    Map<UUID, VaultAnchor.Mismatch> mismatched = new HashMap<>();
    List<VaultItem> found = anchor.listing(mismatched, () -> items.findByUserIdOrderByUpdatedAtDesc(user.getId()));
    List<VaultItemView> views = new ArrayList<>();
    Set<UUID> deleted = deletedIds(found);
    for (VaultItem item : found)
      // ADR-0036 §2 and §5: an item in Recently deleted is checked against the anchor but not listed, unless it differs
      // from the anchor: its deletion date may have been written behind it, so it is listed as unavailable.
      if (mismatched.containsKey(item.getId()))
        views.add(VaultItemView.unavailable(item.getId()));
      else if (!item.isDeleted())
        // ADR-0031 §2: toView lists a row whose kind and policy ID disagree as unavailable too.
        views.add(toView(item, deleted));
    for (UUID missing : anchor.missing(user.getId(), found.stream().map(VaultItem::getId).toList()))
      views.add(VaultItemView.unavailable(missing));
    return views;
  }

  @Transactional(readOnly = true)
  public VaultItemView get(UserAccount user, UUID id) {
    return toView(requireOwned(user, id));
  }

  /**
   * ADR-0031 §5: removes the recovery code at {@code index} (its place in the list as last revealed) and seals the rest
   * as the item's next generation. {@code generation} must be the one that reveal reported, so a second tab cannot
   * remove a different code; the last code is never removed.
   */
  @Transactional
  public VaultItemView useRecoveryCode(UserAccount user, UUID id, int index, long generation) {
    lockOwner(user);
    VaultItem item = requireOwned(user, id);
    if (VaultItemKinds.require(item) != CredentialKind.RECOVERY_CODES)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "This item does not hold recovery codes");
    if (revealedGeneration(item) == null || item.getGeneration() != generation)
      throw new ItemChanged();
    String list = openPassword(item);
    String remaining;
    try {
      remaining = CredentialKinds.withoutRecoveryCode(list, index);
    } catch (IllegalArgumentException refused) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        CredentialKinds.recoveryCodes(list).size() == 1
          ? "Replace the list instead of using its last code"
          : "No recovery code at that position");
    }
    store(item,
      sealPassword(remaining, VaultItemMetadata.of(item), item.getUserId(), item.getId(), nextGeneration(item)));
    item.setCodesLeft(CredentialKinds.recoveryCodes(remaining).size());
    item.setUpdatedAt(Instant.now());
    items.save(item);
    return toView(item);
  }

  @Transactional(readOnly = true)
  public VaultItemSecretView reveal(UserAccount user, UUID id) {
    VaultItem item = requireOwned(user, id);
    VaultItemKinds.require(item);
    String password = openPassword(item);
    return new VaultItemSecretView(toView(item), password, revealedGeneration(item));
  }

  /**
   * ADR-0025 §3: the generation a reveal reports for the browser check. Only a row opened under item AAD v2 reports
   * one, because only then did the decryption itself prove the generation the envelope was sealed for; a row on an
   * older AAD reports none, so the browser never records an unauthenticated generation.
   */
  static Long revealedGeneration(VaultItem item) {
    Integer aad = item.getAadVersion();
    // Item AAD v3 (ADR-0035 §3) binds the generation as v2 does.
    return aad != null && (aad == VaultItemAad.VERSION_ITEM_V2 || aad == VaultItemAad.VERSION_ITEM_V3)
      ? Long.valueOf(item.getGeneration())
      : null;
  }

  @Transactional
  public VaultItemView create(UserAccount user, CreateVaultItemRequest request) {
    CredentialKind kind = kindOf(request.kind());
    if (request.label() == null || request.label().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "label required");
    }
    if (kind == CredentialKind.BACKUP_PASSPHRASE && !Boolean.TRUE.equals(request.generate()))
      // ADR-0031 §4: before the owner lock, since it costs one password hash.
      refuseAccountPassword(user, request.password());
    lockOwner(user);
    Instant now = Instant.now();
    Instant expiresAt = resolveExpiry(request.expiresInDays(), request.expiresAt(), now);
    String username = blankToNull(request.username());
    String url = blankToNull(request.url());
    String itemRules = itemRulesOf(request.itemRules());
    if (itemRules != null && kind != CredentialKind.LOGIN)
      throw new ItemRulesRefused("item_rules.not_login");
    ItemCheck check = kind == CredentialKind.LOGIN
      ? currentPolicy(user, url, itemRules, true, request.policyId())
      : kindPolicy(user, kind, request.policyId());
    String policyId = check.policy().id();
    String password = resolvePassword(request, check, username);
    assertValid(check, password, username);
    UUID forItem = forItemOf(user, kind, request.forItem());
    rejectDuplicate(user.getId(), kind, username, url, password);

    UUID itemId = UUID.randomUUID();
    String label = request.label().trim();
    // A new row starts at generation 1 (ADR-0025 §1), so it is sealed for generation 1, with its metadata (ADR-0035).
    Sealed sealed = sealPassword(password, new VaultItemMetadata(label, url, username, check.itemRules(), policyId),
      user.getId(), itemId, 1);
    VaultItem item = new VaultItem(itemId, user.getId(), label, url, username, sealed.envelope(), policyId,
      sealed.aadVersion(), expiresAt, now,
      request.notifyBeforeDays() == null ? Integer.valueOf(14) : request.notifyBeforeDays(), now, now);
    item.setKind(kind);
    item.setForItem(forItem);
    item.setItemRules(check.itemRules());
    if (kind == CredentialKind.RECOVERY_CODES)
      item.setCodesLeft(CredentialKinds.recoveryCodes(password).size());
    store(item, sealed);
    items.save(item);
    return toView(item);
  }

  @Transactional
  public VaultItemView update(UserAccount user, UUID id, UpdateVaultItemRequest request) {
    boolean newSecret = request.password() != null && !request.password().isBlank();
    if (newSecret) {
      // ADR-0031 §4: a new backup passphrase is compared with the account password before the owner lock. The kind
      // never changes, so reading it before the lock is safe.
      // A scalar read: loading the entity here would leave a stale copy in the persistence context after the lock.
      String stored = items.findKindByIdAndUserId(id, user.getId())
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "vault item not found"));
      if (CredentialKind.BACKUP_PASSPHRASE.wireValue().equals(stored))
        refuseAccountPassword(user, request.password());
    }
    lockOwner(user);
    VaultItem item = requireOwned(user, id);
    CredentialKind kind = VaultItemKinds.require(item);
    if (request.kind() != null && !request.kind().equals(kind.wireValue()))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "An item's kind cannot be changed");
    if (request.forItem() != null)
      // ADR-0036 §2: an existing link to a login in Recently deleted stays; a new one is refused.
      item.setForItem(request.forItem().isBlank()
        ? null
        : sameLink(request.forItem(), item.getForItem())
          ? item.getForItem()
          : forItemOf(user, kind, request.forItem()));
    // ADR-0032 §5: null keeps the item's own rules, empty removes them, a string replaces them. They change only with a
    // new password, which is sealed under the policy ID that names them.
    String offeredRules = request.itemRules() == null ? null : itemRulesOf(request.itemRules());
    // A client that sends the item's own rules back unchanged, for example with a label edit, changes nothing.
    boolean sameRules = request.itemRules() != null && Objects.equals(offeredRules, VaultItemRules.active(item));
    if (request.itemRules() != null && !newSecret && !sameRules)
      throw new ItemRulesRefused("item_rules.needs_new_password");
    if (offeredRules != null && kind != CredentialKind.LOGIN)
      throw new ItemRulesRefused("item_rules.not_login");
    Instant expiresAt = resolveExpiry(request.expiresInDays(), request.expiresAt(), Instant.now());
    if (request.label() != null && !request.label().isBlank()) {
      item.setLabel(request.label().trim());
    }
    if (request.url() != null) {
      item.setUrl(blankToNull(request.url()));
    }
    if (request.username() != null) {
      item.setUsername(blankToNull(request.username()));
    }
    if (newSecret) {
      // The item's URL as it will be saved: the site's rules come from it (ADR-0030 §3); other kinds use their own.
      // The item's own rules stay when the request names none and they still apply; offered rules must apply.
      ItemCheck check = kind == CredentialKind.LOGIN
        ? request.itemRules() == null
          ? currentPolicy(user, item.getUrl(), VaultItemRules.active(item), false, request.policyId())
          : currentPolicy(user, item.getUrl(), offeredRules, true, request.policyId())
        : kindPolicy(user, kind, request.policyId());
      String policyId = check.policy().id();
      assertValid(check, request.password(), item.getUsername());
      item.setPolicyId(policyId);
      item.setItemRules(check.itemRules());
      store(item, sealPassword(request.password(), VaultItemMetadata.of(item), item.getUserId(), item.getId(),
        nextGeneration(item)));
      if (kind == CredentialKind.RECOVERY_CODES)
        item.setCodesLeft(CredentialKinds.recoveryCodes(request.password()).size());
      item.setLastRotatedAt(Instant.now());
    } else {
      // ADR-0035 §1: every edit is a new generation, so the metadata sealed for it, and the password sealed again
      // beside it, replace the earlier envelopes, which no longer open.
      store(item, resealToWriteKey(item, writeSealV2));
    }
    if (expiresAt != null) {
      item.setExpiresAt(expiresAt);
    }
    if (request.notifyBeforeDays() != null) {
      item.setNotifyBeforeDays(request.notifyBeforeDays());
    }
    item.setUpdatedAt(Instant.now());
    items.save(item);
    return toView(item);
  }

  /**
   * ADR-0036 §1: moves the item to Recently deleted. Its links stay, so recovering a login brings them back; the purge
   * or a permanent delete clears them.
   */
  @Transactional
  public void delete(UserAccount user, UUID id) {
    lockOwner(user);
    VaultItem item = requireOwned(user, id);
    item.moveToRecentlyDeleted(Instant.now());
    items.dropPendingReminders(List.of(id));
  }

  /**
   * Clears the For link of the owner's items that name one of {@code deleted} (ADR-0031 §3). The database would clear it
   * too, but behind the rollback anchor, whose details digest covers the link (ADR-0035 §5).
   */
  void unlink(UUID owner, Collection<UUID> deleted) {
    for (VaultItem linked : items.findByUserIdAndForItemIn(owner, deleted))
      if (!deleted.contains(linked.getId()))
        linked.setForItem(null);
  }

  private void lockOwner(UserAccount user) {
    users.findForPolicyUpdate(user.getId())
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "account unavailable"));
  }

  private static Instant resolveExpiry(Integer days, Instant absolute, Instant now) {
    if (days != null && absolute != null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose an expiry date or a duration, not both");
    }
    if (absolute != null) {
      if (!absolute.isAfter(now) || absolute.isAfter(MAX_CALENDAR_EXPIRY)) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Expiry date must be in the future and within the supported calendar");
      }
      return absolute;
    }
    // Preserve the existing relative-day API, including callers importing already-expired items.
    return days == null ? null : now.plus(days, ChronoUnit.DAYS);
  }

  /**
   * The rules for an item with this URL, found on the server from the URL and the pinned site list (ADR-0030 §3), or
   * the item's own rules where they apply (ADR-0032 §4). Offered rules ({@code required}) that do not apply refuse the
   * save; kept rules that no longer apply give way to what the URL finds. A client that sends a policy ID must name
   * these rules, so it cannot choose weaker ones.
   */
  private ItemCheck currentPolicy(UserAccount user, String url, String itemRules, boolean required,
    String requestedId) {
    AccountPasswordPolicyService.AccountRules account = accountPolicies.forItems(user);
    ItemPasswordPolicies.ItemRules resolved;
    try {
      resolved = itemPolicies.resolve(account, url, itemRules);
    } catch (PasswordRulesException malformed) {
      // Kept rules that a later, stricter parser refuses give way to what the URL finds, like rules that no longer
      // apply; offered rules are refused with the parser's code.
      if (required)
        throw new ItemRulesRefused(malformed.code());
      resolved = itemPolicies.resolve(account, url);
    }
    if (itemRules != null && !resolved.itemRulesApply()) {
      if (required)
        throw new ItemRulesRefused(refusal(resolved.status()));
      resolved = itemPolicies.resolve(account, url);
    }
    PasswordPolicy policy = resolved.policy();
    if (requestedId != null && !requestedId.isBlank() && !policy.id().equals(requestedId)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Password policy changed. Reload the form.");
    }
    return new ItemCheck(policy, account.policy(), null, resolved.itemRulesApply() ? itemRules : null);
  }

  /** The shortest password Keynest generates under an item's own rules (ADR-0032 §4). */
  static final int MIN_GENERATED_FOR_ITEM_RULES = 8;

  /** The violation code for offered item rules that do not apply (ADR-0032 §4). */
  private static String refusal(ItemPasswordPolicies.Status status) {
    return switch (status) {
      case LISTED_SITE_WINS -> "item_rules.listed_site";
      case SWITCHED_OFF -> "item_rules.switched_off";
      case NO_HTTPS_ADDRESS -> "item_rules.needs_https";
      default -> "item_rules.cannot_apply";
    };
  }

  /** A request's item rules as stored, or {@code null}. */
  private static String itemRulesOf(String requested) {
    try {
      return ItemRulesText.normalize(requested);
    } catch (IllegalArgumentException refused) {
      throw new ItemRulesRefused(refused.getMessage());
    }
  }

  /** ADR-0032 §4: the item's own rules cannot be used; {@code code} says why. */
  static final class ItemRulesRefused extends RuntimeException {
    private final String code;

    ItemRulesRefused(String code) {
      super("item rules refused");
      this.code = code;
    }

    String code() {
      return code;
    }
  }

  /**
   * The rules an item resolved to, and the account's own rules beside them. {@code kind} is {@code null} for a login,
   * whose rules are the account's or the website's.
   */
  private record ItemCheck(PasswordPolicy policy, PasswordPolicy account, CredentialKind kind, String itemRules) {
    ItemCheck(PasswordPolicy policy, PasswordPolicy account, CredentialKind kind) {
      this(policy, account, kind, null);
    }
  }

  /** The kind named in a request; {@code login} when none is named. */
  private static CredentialKind kindOf(String requested) {
    if (requested == null || requested.isBlank())
      return CredentialKind.LOGIN;
    try {
      return CredentialKind.fromWire(requested);
    } catch (IllegalArgumentException unknown) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown item kind");
    }
  }

  /**
   * ADR-0031 §1: a non-login kind's own rules. A backup passphrase also refuses the account's blocked strings. A
   * client that sends a policy ID must name the kind's.
   */
  private ItemCheck kindPolicy(UserAccount user, CredentialKind kind, String requestedId) {
    PasswordPolicy account = accountPolicies.forItems(user).policy();
    PasswordPolicy policy = CredentialKinds.policy(kind);
    if (requestedId != null && !requestedId.isBlank() && !policy.id().equals(requestedId))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Password policy changed. Reload the form.");
    if (kind == CredentialKind.BACKUP_PASSPHRASE && !account.bannedSubstrings().isEmpty())
      policy = withBlockedStrings(policy, account.bannedSubstrings());
    return new ItemCheck(policy, account, kind);
  }

  /** The kind's rules with the account's blocked strings added; nothing else of the account's applies. */
  static PasswordPolicy withBlockedStrings(PasswordPolicy base, List<String> blocked) {
    List<String> banned = new ArrayList<>(base.bannedSubstrings());
    banned.addAll(blocked);
    return PasswordPolicy.builder().id(base.id()).minLength(base.minLength()).maxLength(base.maxLength())
      .requireUpper(base.requireUpper()).requireLower(base.requireLower()).requireDigit(base.requireDigit())
      .requireSymbol(base.requireSymbol()).minCategories(base.minCategories()).excludeAmbiguous(base.excludeAmbiguous())
      .forbidWhitespace(base.forbidWhitespace()).forbidUsernameSubstring(base.forbidUsernameSubstring())
      .maxAgeDays(base.maxAgeDays()).bannedSubstrings(banned).bannedRegexes(base.bannedRegexes())
      .characterRules(base.characterRules()).maxConsecutive(base.maxConsecutive()).build();
  }

  /**
   * ADR-0031 §3: the For link must name a login item of the same owner, and only an authenticator key or recovery
   * codes carry one. An unknown or foreign ID answers as a missing item.
   */
  private UUID forItemOf(UserAccount user, CredentialKind kind, String requested) {
    if (requested == null || requested.isBlank())
      return null;
    if (kind != CredentialKind.AUTHENTICATOR_KEY && kind != CredentialKind.RECOVERY_CODES)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        "Only an authenticator key or recovery codes link to a login");
    UUID target;
    try {
      target = UUID.fromString(requested);
    } catch (IllegalArgumentException malformed) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a login item to link");
    }
    VaultItem login = items.findByIdAndUserIdAndDeletedAtIsNull(target, user.getId())
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "vault item not found"));
    if (!CredentialKind.LOGIN.wireValue().equals(login.getKind()) || !VaultItemKinds.agrees(login))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a login item to link");
    return target;
  }

  /**
   * ADR-0031 §4: a backup passphrase is never the Keynest account password, checked against the stored hash under the
   * password-hashing admission. The candidate is not kept.
   */
  private void refuseAccountPassword(UserAccount user, String candidate) {
    if (candidate == null || candidate.isEmpty() || user.getPasswordHash() == null)
      return;
    // A candidate the kind's own rules refuse is refused later anyway, so it costs no hash and no comparison.
    if (!CredentialKinds.validate(CredentialKind.BACKUP_PASSPHRASE, candidate, null).valid())
      return;
    // The answer says whether a guess is the account password, so each owner gets a bounded number of comparisons per
    // window, shared by every instance, whatever client or session asks (the other account-password checks sit on
    // rate-limited routes).
    if (rateLimits.isEnabled())
      switch (windows.hit(ACCOUNT_PASSWORD_CHECK, user.getId().toString())) {
        case ALLOWED -> {
        }
        case LIMITED, FULL -> throw new AccountPasswordCheckLimited(rateLimits.getWindowSeconds());
        case UNAVAILABLE -> throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
          "Password checks are unavailable. Try again shortly.");
      }
    if (hashing.verifyAndClear(PasswordHashingService.Work.owner(user.getId()), candidate.toCharArray(),
      user.getPasswordHash()))
      throw new PolicyRejected(List.of(SAME_AS_ACCOUNT_PASSWORD));
  }

  /** The rate-limit key for the backup passphrase comparison with the account password, per owner. */
  static final String ACCOUNT_PASSWORD_CHECK = "vault:backup-passphrase-account-password-check";

  /** Too many backup passphrase comparisons for this owner in the current window. */
  static final class AccountPasswordCheckLimited extends RuntimeException {
    private final int retryAfterSeconds;

    AccountPasswordCheckLimited(int retryAfterSeconds) {
      this.retryAfterSeconds = retryAfterSeconds;
    }

    int retryAfterSeconds() {
      return retryAfterSeconds;
    }
  }

  /** The violation code for a backup passphrase equal to the account password (ADR-0031 §4). */
  static final String SAME_AS_ACCOUNT_PASSWORD = "secret.same_as_account_password";

  private String resolvePassword(CreateVaultItemRequest request, ItemCheck check, String username) {
    if (Boolean.TRUE.equals(request.generate())) {
      // ADR-0032 threat model: under an item's own rules Keynest generates no password shorter than 8 characters.
      if (check.itemRules() != null && check.policy().maxLength() < MIN_GENERATED_FOR_ITEM_RULES)
        throw new ItemRulesRefused("item_rules.too_short_to_generate");
      if (check.kind() != null && !check.kind().generated())
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Keynest does not generate this kind");
      for (int attempt = 0; attempt < 100; attempt++) {
        if (check.kind() != null) {
          String candidate = passwordGenerator.generate(CredentialKinds.generationPolicy(check.kind()));
          if (CredentialKinds.validate(check.kind(), candidate, username, check.policy()).valid())
            return candidate;
          continue;
        }
        String candidate = passwordGenerator.generate(check.policy());
        if (checks.validate(candidate, check.policy(), username, check.account()).valid())
          return candidate;
      }
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a different username or policy");
    }
    if (request.password() == null || request.password().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "password required unless generate=true");
    }
    return request.password();
  }

  private void rejectDuplicate(UUID userId, CredentialKind kind, String username, String url, String password) {
    byte[] expected = password.getBytes(StandardCharsets.UTF_8);
    // ADR-0031 §6: only items of the same kind count as duplicates.
    // ADR-0035 §4: the details are sealed, so the owner's items of this kind are matched on username and URL in
    // memory, and only the matching ones are loaded and opened, as the database query did before.
    String wantedUsername = Objects.toString(username, "");
    String wantedUrl = Objects.toString(url, "");
    try {
      for (VaultMetadataQueries.Listed listed : queries.all(userId, kind.wireValue())) {
        VaultItemMetadata details = listed.metadata();
        if (details == null || !Objects.toString(details.username(), "").trim().equals(wantedUsername)
          || !Objects.toString(details.url(), "").trim().equals(wantedUrl))
          continue;
        VaultItem item = items.findByIdAndUserId(listed.row().id(), userId).orElse(null);
        if (item != null && matchesPassword(item, expected))
          throw new DuplicateItem();
      }
    } finally {
      Arrays.fill(expected, (byte) 0);
    }
  }

  private boolean matchesPassword(VaultItem item, byte[] expected) {
    // A row whose kind and policy ID disagree is not a duplicate of anything; it is never opened.
    if (!VaultItemKinds.agrees(item))
      return false;
    byte[] existing = openPasswordBytes(item);
    try {
      return MessageDigest.isEqual(expected, existing);
    } finally {
      Arrays.fill(existing, (byte) 0);
    }
  }

  private void assertValid(ItemCheck check, String password, String username) {
    ValidationResult result = check.kind() == null
      ? checks.validate(password, check.policy(), username, check.account())
      : CredentialKinds.validate(check.kind(), password, username, check.policy());
    if (!result.valid()) {
      throw new PolicyRejected(List.copyOf(result.violations()));
    }
  }

  static final class PolicyRejected extends RuntimeException {
    private final List<String> violations;

    PolicyRejected(List<String> violations) {
      super("Vault password policy rejected the password");
      this.violations = violations;
    }

    List<String> violations() {
      return violations;
    }
  }

  static final class DuplicateItem extends RuntimeException {
  }

  /** The item changed since the reveal the request was based on (ADR-0031 §5). */
  static final class ItemChanged extends RuntimeException {
  }

  /**
   * A freshly sealed envelope, the item AAD version it was sealed under and the generation that AAD names (item AAD v2
   * and v3). {@code metadataEnvelope} holds {@code details} sealed for the same generation (ADR-0035), or is
   * {@code null} when the metadata is written plain. {@link #store} writes them all to a row together.
   */
  record Sealed(byte[] envelope, int aadVersion, long generation, byte[] metadataEnvelope, VaultItemMetadata details) {
    @Override
    public String toString() {
      return "Sealed[redacted]";
    }
  }

  /**
   * Package-local restore reuses this with the receiver's ID and item AAD. With per-user data keys this counts an
   * encryption, so callers run it inside their write transaction, under the owner lock. {@code generation} is the
   * generation the row will have once it holds this envelope: 1 for a new row, {@link #nextGeneration} otherwise.
   */
  Sealed sealPassword(String password, VaultItemMetadata details, UUID userId, UUID itemId, long generation) {
    byte[] plaintext = password.getBytes(StandardCharsets.UTF_8);
    try (VaultKeys.WriteKey key = keys.forWrite(userId, encryptions(writeSealV2))) {
      return sealWith(key, plaintext, userId, itemId, details, generation, writeSealV2);
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /** The seals one write makes under its key: the password, and its metadata when that is sealed (ADR-0035 §1). */
  private int encryptions(boolean sealV2) {
    return metadata.sealsMetadata() ? 2 : 1;
  }

  /**
   * ADR-0024 writer switch: v1 unless the operator selected v2; data keys always write v2 (ADR-0026 §4). Seal v2 writes
   * use item AAD v2, which binds the generation (ADR-0025 §1); Seal v1 writes keep item AAD v1, so an installation that
   * stays on v1 keeps rows that an older build can read.
   */
  private Sealed sealWith(VaultKeys.WriteKey key, byte[] plaintext, UUID userId, UUID itemId, VaultItemMetadata details,
    long generation, boolean sealV2) {
    String policyId = details.policyId();
    if (metadata.sealsWith(key, sealV2)) {
      // ADR-0035 §3: item AAD v3 binds the plain family and the digest of the full ID, which the metadata holds.
      byte[] aad = VaultItemAad.itemV3(userId, itemId, PolicyFamilies.of(policyId), policyId, generation);
      // The password keeps the installation's Seal format (always v2 under a data key); item AAD v3 binds either.
      byte[] envelope = key.seal(seal, plaintext, aad, sealV2);
      return new Sealed(envelope, VaultItemAad.VERSION_ITEM_V3, generation,
        metadata.seal(key, userId, itemId, generation, details), details);
    }
    boolean v2 = key.writesSealV2(sealV2);
    byte[] aad = v2
      ? VaultItemAad.itemV2(userId, itemId, policyId, generation)
      : VaultItemAad.itemV1(userId, itemId, policyId);
    return new Sealed(key.seal(seal, plaintext, aad, sealV2),
      v2 ? VaultItemAad.VERSION_ITEM_V2 : VaultItemAad.VERSION_ITEM_V1, generation, null, details);
  }

  /** The generation a row will have once it holds a new envelope (ADR-0025 §1). */
  static long nextGeneration(VaultItem item) {
    return Math.addExact(item.getGeneration(), 1);
  }

  /**
   * Writes a sealed envelope and its AAD version to an existing row. Setting a new envelope raises the row's generation
   * by one, which must be the generation the envelope was sealed for.
   */
  static void store(VaultItem item, Sealed sealed) {
    // The metadata sealed beside the password must be the item's details as they are now (ADR-0035 §1).
    if (!sealed.details().equals(VaultItemMetadata.of(item)))
      throw new IllegalStateException("vault item details changed after they were sealed");
    item.setEnvelopeBytes(sealed.envelope());
    item.setAadVersion(sealed.aadVersion());
    requireGeneration(item, sealed);
    if (sealed.metadataEnvelope() != null)
      item.storeSealedMetadata(sealed.metadataEnvelope());
    else
      item.storePlainMetadata();
  }

  /** Refuses a write whose envelope was sealed for another generation than the row has (ADR-0025 §1). */
  static void requireGeneration(VaultItem item, Sealed sealed) {
    if (item.getGeneration() != sealed.generation())
      throw new IllegalStateException("vault item generation does not match its sealed generation");
  }

  // Package-local bulk export also calls this only after authorizing the complete selection.
  String openPassword(VaultItem item) {
    byte[] plaintext = openPasswordBytes(item);
    try {
      return new String(plaintext, StandardCharsets.UTF_8);
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /**
   * Package-local: the health check (ADR-0028) opens each item through this same read path and zeroes the buffer. A
   * row whose kind and policy ID disagree is refused before it is opened (ADR-0031 §2).
   */
  byte[] openPasswordBytes(VaultItem item) {
    VaultItemKinds.require(item);
    return openEnvelope(item);
  }

  /**
   * The envelope alone, for the Seal migration and the data key reseal, which keep the row's policy ID and kind as
   * they are and must not stop on a row that a database writer changed.
   */
  private byte[] openEnvelope(VaultItem item) {
    // ADR-0025 §1: with keynest.vault.aad-floor=v2, a row below item AAD v2 is refused before it is opened, whatever
    // its envelope, so a database writer cannot put back an envelope from before the migration under aad_version 1.
    if (floors.aadV2() && (item.getAadVersion() == null || item.getAadVersion() < VaultItemAad.VERSION_ITEM_V2))
      throw new SealFormatException();
    byte[] aad = switch (item.getAadVersion() == null ? 0 : item.getAadVersion()) {
      case 0 -> item.getPolicyId().getBytes(StandardCharsets.UTF_8);
      case VaultItemAad.VERSION_ITEM_V1 -> VaultItemAad.itemV1(item.getUserId(), item.getId(), item.getPolicyId());
      case VaultItemAad.VERSION_ITEM_V2 ->
        VaultItemAad.itemV2(item.getUserId(), item.getId(), item.getPolicyId(), item.getGeneration());
      // ADR-0035 §3: the family of the full ID the sealed metadata holds, which loading checked against the column.
      case VaultItemAad.VERSION_ITEM_V3 -> VaultItemAad.itemV3(item.getUserId(), item.getId(),
        PolicyFamilies.of(item.getPolicyId()), item.getPolicyId(), item.getGeneration());
      default -> throw new IllegalStateException("unsupported vault item AAD version: " + item.getAadVersion());
    };
    // Dual read (ADR-0024 §5): v1 and v2 rows open whichever format new writes use, down to the operator floor.
    // ADR-0026 §1: the envelope's key ID picks the key, and a data key resolves only within the item's own user.
    byte[] key = keys.forRead(item.getUserId(), item.getEnvelopeBytes());
    try {
      return seal.open(item.getEnvelopeBytes(), key, aad, readable());
    } finally {
      Arrays.fill(key, (byte) 0);
    }
  }

  /** The Seal formats a read accepts: only v2 once the Seal floor is raised. */
  private Set<SealFormat> readable() {
    return floors.sealV2() ? EnumSet.of(SealFormat.V2) : EnumSet.allOf(SealFormat.class);
  }

  /**
   * Whether the Seal v2 migration still has to rewrite this row: not v2, or not on item AAD v2 (ADR-0025 §1). A row on
   * item AAD v2 is never rewritten to a lower version.
   */
  static boolean needsSealMigration(VaultItem item) {
    byte[] envelope = item.getEnvelopeBytes();
    Integer aad = item.getAadVersion();
    // Item AAD v3 (ADR-0035 §3) is current too; moving between v2 and v3 is the metadata job's.
    return envelope.length == 0 || envelope[0] != 2 || aad == null
      || aad != VaultItemAad.VERSION_ITEM_V2 && aad != VaultItemAad.VERSION_ITEM_V3;
  }

  /**
   * Whether the migration still has to rewrite this row: to Seal v2 with item AAD v2, and with data key writes also to
   * the owner's data key (ADR-0026 §4).
   */
  boolean needsMigration(VaultItem item) {
    return needsSealMigration(item) || keys.dataKeyWrites() && !item.onDataKey();
  }

  /** Whether the migration pass also moves rows to per-user data keys. */
  boolean migratesToDataKeys() {
    return keys.dataKeyWrites();
  }

  /**
   * ADR-0024 §5 migration step: opens with the row's recorded AAD (legacy {@code policyId}, item AAD v1 or v2) and
   * seals the same plaintext as Seal v2 under item AAD v2 for the row's next generation (ADR-0025 §1). The caller
   * stores it with {@link #store} in the same transaction.
   */
  Sealed resealForMigration(VaultItem item) {
    if (!writeSealV2)
      throw new IllegalStateException("the Seal v2 migration requires keynest.vault.seal-format=v2");
    return resealToWriteKey(item);
  }

  /** Whether this row is sealed with one of its owner's retiring data keys (ADR-0026 §3). */
  boolean needsDataKeyReseal(VaultItem item) {
    // ADR-0035 §5: the sealed metadata moves with the password; both are sealed under one key per write.
    return keys.namesRetiringDataKey(item.getUserId(), item.getEnvelopeBytes())
      || item.getMetadataEnvelope() != null && keys.namesRetiringDataKey(item.getUserId(), item.getMetadataEnvelope());
  }

  /**
   * ADR-0026 §3 reseal after a data key rotation: opens the row with its recorded AAD and seals the same plaintext with
   * the owner's active data key (created if the rotation left none), always as Seal v2 under item AAD v2, as data key
   * writes always are. The caller stores it with {@link #store} in the same transaction.
   */
  Sealed resealToActiveDataKey(VaultItem item) {
    if (!keys.dataKeyWrites())
      throw new IllegalStateException("a data key reseal needs data key writes");
    return resealToWriteKey(item);
  }

  private Sealed resealToWriteKey(VaultItem item) {
    return resealToWriteKey(item, true);
  }

  /** {@code sealV2}: the Seal format to write unless the key is a data key, which always writes v2. */
  private Sealed resealToWriteKey(VaultItem item, boolean sealV2) {
    byte[] plaintext = openEnvelope(item);
    try (VaultKeys.WriteKey key = keys.forWrite(item.getUserId(), encryptions(sealV2))) {
      return sealWith(key, plaintext, item.getUserId(), item.getId(), VaultItemMetadata.of(item), nextGeneration(item),
        sealV2);
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
  }

  /**
   * ADR-0035 §6 and §7: whether the metadata job still has to rewrite this row. In the sealed mode, a row with plain
   * metadata, once it is on its owner's data key when new items use data keys; in the plain mode, a row with sealed
   * metadata. Rows the keyring migration has not moved yet are left to it.
   */
  boolean needsMetadataMigration(VaultItem item) {
    if (item.isMetadataUnreadable())
      return false;
    if (!metadata.sealsMetadata())
      return item.getMetadataEnvelope() != null;
    if (item.getMetadataEnvelope() != null)
      return false;
    // With data key writes the keyring migration moves a row to its owner's data key first (§6).
    return !keys.dataKeyWrites() || VaultKeys.namesDataKey(item.getEnvelopeBytes());
  }

  /**
   * ADR-0035 §6 and §7: opens the row with its recorded AAD and seals the same password, with its metadata sealed or
   * plain as the mode says, for the row's next generation. The caller stores it with {@link #store}.
   */
  Sealed resealMetadata(VaultItem item) {
    return resealToWriteKey(item, writeSealV2);
  }

  /**
   * ADR-0036 §3: brings an item back from Recently deleted. An equal item added since answers as a duplicate, as a create
   * would; the item, its envelope and its links are otherwise as they were.
   */
  @Transactional
  public VaultItemView recover(UserAccount user, UUID id) {
    lockOwner(user);
    VaultItem item = items.findByIdAndUserId(id, user.getId()).filter(VaultItem::isDeleted)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "vault item not found"));
    CredentialKind kind = VaultItemKinds.require(item);
    byte[] plaintext = openEnvelope(item);
    try {
      rejectDuplicate(user.getId(), kind, item.getUsername(), item.getUrl(),
        new String(plaintext, StandardCharsets.UTF_8));
    } finally {
      Arrays.fill(plaintext, (byte) 0);
    }
    item.recover();
    return toView(item);
  }

  /** The owner's item in the Vault; an item in Recently deleted answers as missing (ADR-0036 §2). */
  private VaultItem requireOwned(UserAccount user, UUID id) {
    return items.findByIdAndUserIdAndDeletedAtIsNull(id, user.getId())
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "vault item not found"));
  }

  private static Set<UUID> deletedIds(List<VaultItem> rows) {
    Set<UUID> deleted = new HashSet<>();
    for (VaultItem row : rows)
      if (row.isDeleted())
        deleted.add(row.getId());
    return deleted;
  }

  /** ADR-0036 §2: whether the login this item links to is in Recently deleted, read by ID alone. */
  private boolean linkedLoginDeleted(VaultItem item) {
    return item.getForItem() != null && items.countDeleted(item.getForItem(), item.getUserId()) > 0;
  }

  private static boolean sameLink(String requested, UUID current) {
    try {
      return current != null && UUID.fromString(requested).equals(current);
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }

  private VaultItemView toView(VaultItem item) {
    return toView(item, linkedLoginDeleted(item) ? Set.of(item.getForItem()) : Set.of());
  }

  /** {@code deletedLogins}: IDs of the owner's logins in Recently deleted, so a link to one is flagged (ADR-0036 §2). */
  private VaultItemView toView(VaultItem item, Set<UUID> deletedLogins) {
    if (item.isMetadataUnreadable())
      return VaultItemView.metadataUnreadable(item.getId());
    if (!VaultItemKinds.agrees(item))
      return VaultItemView.kindMismatch(item.getId());
    return new VaultItemView(item.getId(), item.getLabel(), item.getUrl(), item.getUsername(), item.getPolicyId(),
      item.getExpiresAt(), item.getLastRotatedAt(), item.getNotifyBeforeDays(), item.getCreatedAt(),
      item.getUpdatedAt(), false, item.getKind(), item.getCodesLeft(), item.getForItem(), null,
      VaultItemRules.active(item), VaultItemRules.unavailable(item) ? Boolean.TRUE : null,
      item.getForItem() != null && deletedLogins.contains(item.getForItem()) ? Boolean.TRUE : null);
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  /**
   * {@code kind} is a {@link CredentialKind} wire value ({@code null} for a login); {@code forItem} is the ID of the
   * login an authenticator key or recovery codes belong to (ADR-0031 §3).
   */
  public record CreateVaultItemRequest(String label, String url, String username, String password, Boolean generate,
    String policyId, Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt, String kind, String forItem,
    String itemRules) {
    public CreateVaultItemRequest(String label, String url, String username, String password, Boolean generate,
      String policyId, Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt, String kind,
      String forItem) {
      this(label, url, username, password, generate, policyId, expiresInDays, notifyBeforeDays, expiresAt, kind,
        forItem, null);
    }

    public CreateVaultItemRequest(String label, String url, String username, String password, Boolean generate,
      String policyId, Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt) {
      this(label, url, username, password, generate, policyId, expiresInDays, notifyBeforeDays, expiresAt, null, null);
    }

    public CreateVaultItemRequest(String label, String url, String username, String password, Boolean generate,
      String policyId, Integer expiresInDays, Integer notifyBeforeDays) {
      this(label, url, username, password, generate, policyId, expiresInDays, notifyBeforeDays, null);
    }
  }

  /**
   * {@code kind}, when sent, must be the item's own kind; {@code forItem} {@code null} keeps the link, empty clears it,
   * an ID sets it (ADR-0031 §3). {@code itemRules} {@code null} keeps the item's own rules, empty removes them, a
   * string replaces them; either change needs a new password (ADR-0032 §5).
   */
  public record UpdateVaultItemRequest(String label, String url, String username, String password, String policyId,
    Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt, String kind, String forItem, String itemRules) {
    public UpdateVaultItemRequest(String label, String url, String username, String password, String policyId,
      Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt, String kind, String forItem) {
      this(label, url, username, password, policyId, expiresInDays, notifyBeforeDays, expiresAt, kind, forItem, null);
    }

    public UpdateVaultItemRequest(String label, String url, String username, String password, String policyId,
      Integer expiresInDays, Integer notifyBeforeDays, Instant expiresAt) {
      this(label, url, username, password, policyId, expiresInDays, notifyBeforeDays, expiresAt, null, null);
    }

    public UpdateVaultItemRequest(String label, String url, String username, String password, String policyId,
      Integer expiresInDays, Integer notifyBeforeDays) {
      this(label, url, username, password, policyId, expiresInDays, notifyBeforeDays, null);
    }
  }

  /**
   * An item's details. {@code unavailable} marks an item that differs from the rollback anchor (ADR-0025) or whose kind
   * and policy ID disagree (ADR-0031 §2): only its ID and {@code unavailableReason} are shown. {@code codesLeft} is
   * set for recovery codes only, {@code forItem} for an authenticator key or recovery codes linked to a login.
   * {@code itemRules} is the item's own rules string in force (ADR-0032 §5); {@code itemRulesUnavailable} is
   * {@code true} when the policy ID names the item's own rules but the stored string does not match it, so the item is
   * checked against the rules its URL finds.
   */
  public record VaultItemView(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
    Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable,
    String kind, Integer codesLeft, UUID forItem, String unavailableReason, String itemRules,
    Boolean itemRulesUnavailable, Boolean forItemDeleted) {

    public VaultItemView(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
      Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable,
      String kind, Integer codesLeft, UUID forItem, String unavailableReason, String itemRules,
      Boolean itemRulesUnavailable) {
      this(id, label, url, username, policyId, expiresAt, lastRotatedAt, notifyBeforeDays, createdAt, updatedAt,
        unavailable, kind, codesLeft, forItem, unavailableReason, itemRules, itemRulesUnavailable, null);
    }

    public VaultItemView(UUID id, String label, String url, String username, String policyId, Instant expiresAt,
      Instant lastRotatedAt, Integer notifyBeforeDays, Instant createdAt, Instant updatedAt, boolean unavailable,
      String kind, Integer codesLeft, UUID forItem, String unavailableReason) {
      this(id, label, url, username, policyId, expiresAt, lastRotatedAt, notifyBeforeDays, createdAt, updatedAt,
        unavailable, kind, codesLeft, forItem, unavailableReason, null, null);
    }

    /** Why an item is unavailable: it differs from the rollback anchor. */
    public static final String ROLLBACK_ANCHOR = "rollback_anchor";
    /** Why an item is unavailable: its kind and policy ID disagree. */
    public static final String KIND_MISMATCH = "kind_mismatch";
    /** Why an item is unavailable: its sealed details cannot be read (ADR-0035). */
    public static final String METADATA_UNREADABLE = "metadata_unreadable";

    static VaultItemView unavailable(UUID id) {
      return new VaultItemView(id, null, null, null, null, null, null, null, null, null, true, null, null, null,
        ROLLBACK_ANCHOR);
    }

    static VaultItemView metadataUnreadable(UUID id) {
      return new VaultItemView(id, null, null, null, null, null, null, null, null, null, true, null, null, null,
        METADATA_UNREADABLE);
    }

    static VaultItemView kindMismatch(UUID id) {
      return new VaultItemView(id, null, null, null, null, null, null, null, null, null, true, null, null, null,
        KIND_MISMATCH);
    }
  }

  /**
   * A revealed password. {@code generation} is the item generation authenticated by item AAD v2 (ADR-0025 §3), or
   * {@code null} for a row on an older AAD, whose generation the decryption did not prove.
   */
  public record VaultItemSecretView(VaultItemView item, String password, Long generation) {
    /** T11: never print the revealed password, whatever logs a response object. */
    @Override
    public String toString() {
      return "VaultItemSecretView[redacted]";
    }
  }
}
