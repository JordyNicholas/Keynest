package dev.keynest.manager.vault;

import dev.keynest.manager.instance.InstallationClaimLost;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.RevealBudget;
import dev.keynest.manager.auth.UserAccount;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping(path = ApiPaths.VAULT_ITEMS, produces = MediaType.APPLICATION_JSON_VALUE)
public class VaultController {

  private final VaultService vaultService;
  private final RevealBudget revealBudget;

  public VaultController(VaultService vaultService, RevealBudget revealBudget) {
    this.vaultService = vaultService;
    this.revealBudget = revealBudget;
  }

  @ExceptionHandler(VaultService.PolicyRejected.class)
  ResponseEntity<PolicyError> policyRejected(VaultService.PolicyRejected failure) {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(new PolicyError("VAULT_PASSWORD_POLICY", failure.violations()));
  }

  record PolicyError(String code, List<String> violations) {
  }

  /**
   * ADR-0032 §4: the item's own rules cannot be used. The single violation code says why: a parser code
   * ({@code rules.*}) or {@code item_rules.*}.
   */
  @ExceptionHandler(VaultService.ItemRulesRefused.class)
  ResponseEntity<PolicyError> itemRulesRefused(VaultService.ItemRulesRefused refused) {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(new PolicyError("VAULT_ITEM_RULES", List.of(refused.code())));
  }

  /** ADR-0033 §2: this browser session used its reveals; the owner proves the password at /browser/unlock. */
  static final class RevealUnlockRequired extends RuntimeException {
    private static final long serialVersionUID = 1L;
    RevealUnlockRequired() {
      super("reveal unlock required", null, false, false);
    }
  }

  @ExceptionHandler(RevealUnlockRequired.class)
  ResponseEntity<Map<String, String>> revealUnlockRequired() {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore())
      .body(Map.of("error", "reveal_unlock_required"));
  }

  @ExceptionHandler(RevealBudget.Unavailable.class)
  ResponseEntity<Map<String, String>> revealBudgetUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("error", "reveal_unavailable"));
  }

  /** ADR-0031 §2: the item's kind and policy ID disagree, so it is neither opened nor changed. */
  /** ADR-0035: the item's sealed details do not open; nothing of it is shown. */
  @ExceptionHandler(VaultItemMetadataUnreadable.class)
  ResponseEntity<Map<String, String>> metadataUnreadable() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_METADATA_UNREADABLE"));
  }

  @ExceptionHandler(VaultItemKindMismatch.class)
  ResponseEntity<Map<String, String>> kindMismatch() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_KIND_MISMATCH"));
  }

  /** ADR-0031 §4: too many backup passphrase comparisons with the account password for this owner. */
  @ExceptionHandler(VaultService.AccountPasswordCheckLimited.class)
  ResponseEntity<Map<String, String>> accountPasswordCheckLimited(VaultService.AccountPasswordCheckLimited limited) {
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore())
      .header(HttpHeaders.RETRY_AFTER, String.valueOf(limited.retryAfterSeconds()))
      .body(Map.of("code", "VAULT_PASSWORD_CHECK_LIMITED"));
  }

  /** ADR-0031 §5: the item changed since the reveal the request was based on; reveal it again. */
  @ExceptionHandler(VaultService.ItemChanged.class)
  ResponseEntity<Map<String, String>> itemChanged() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_CHANGED"));
  }

  @ExceptionHandler(VaultService.DuplicateItem.class)
  ResponseEntity<Map<String, String>> duplicateItem() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_DUPLICATE"));
  }

  /** ADR-0027 §8: this instance lost the installation claim, so the write was refused before its commit. */
  @ExceptionHandler(InstallationClaimLost.class)
  ResponseEntity<Map<String, String>> claimLost() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "INSTANCE_CLAIM_LOST"));
  }

  /**
   * ADR-0025: the rollback anchor could not record the write, so it was refused before its commit, or could not check a
   * read.
   */
  @ExceptionHandler(VaultAnchorUnavailable.class)
  ResponseEntity<Map<String, String>> anchorUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ANCHOR_UNAVAILABLE"));
  }

  /**
   * ADR-0025: the item differs from its owner's rollback anchor, so neither it nor a write that read it is served until
   * the operator acts. The duplicate check refuses a create the same way.
   */
  @ExceptionHandler(VaultItemUnavailable.class)
  ResponseEntity<Map<String, String>> itemUnavailable() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_UNAVAILABLE"));
  }

  /**
   * ADR-0025 §2: the write committed but its anchor record did not. Clients must not retry on this code: they read the
   * vault again and check before trying again.
   */
  @ExceptionHandler(VaultWriteUncertain.class)
  ResponseEntity<Map<String, String>> writeUncertain() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_WRITE_UNCERTAIN"));
  }

  @GetMapping
  public List<VaultService.VaultItemView> list(HttpServletRequest request) {
    // Bearer or, when enabled, CSRF-checked browser cookie; resolved once by central authentication (#413).
    UserAccount user = RequestOwner.require(request);
    return vaultService.list(user);
  }

  @GetMapping("/{id}")
  public VaultService.VaultItemView get(HttpServletRequest request, @PathVariable UUID id) {
    UserAccount user = RequestOwner.require(request);
    return vaultService.get(user, id);
  }

  @PostMapping("/{id}/reveal")
  public ResponseEntity<VaultService.VaultItemSecretView> reveal(HttpServletRequest request, @PathVariable UUID id) {
    UserAccount user = RequestOwner.require(request);
    // ADR-0033 §2: a browser session reveals a bounded number of passwords before the owner proves the password again.
    if (!revealBudget.admit(RequestOwner.browserSession(request)))
      throw new RevealUnlockRequired();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.PRAGMA, "no-cache")
      .header(HttpHeaders.EXPIRES, "0").body(vaultService.reveal(user, id));
  }

  @PostMapping
  public VaultService.VaultItemView create(HttpServletRequest request, @Valid @RequestBody CreateBody body) {
    // Bearer or, when enabled, CSRF-checked browser cookie (#413 slice 6).
    UserAccount user = RequestOwner.require(request);
    return vaultService.create(user,
      new VaultService.CreateVaultItemRequest(body.label(), body.url(), body.username(), body.password(),
        body.generate(), body.policyId(), body.expiresInDays(), body.notifyBeforeDays(), body.expiresAt(), body.kind(),
        body.forItem(), body.itemRules()));
  }

  @PutMapping("/{id}")
  public VaultService.VaultItemView update(HttpServletRequest request, @PathVariable UUID id,
    @Valid @RequestBody UpdateBody body) {
    UserAccount user = RequestOwner.require(request);
    return vaultService.update(user, id,
      new VaultService.UpdateVaultItemRequest(body.label(), body.url(), body.username(), body.password(),
        body.policyId(), body.expiresInDays(), body.notifyBeforeDays(), body.expiresAt(), body.kind(), body.forItem(),
        body.itemRules()));
  }

  /** ADR-0031 §5: removes one recovery code, named by its position and the generation from the reveal. */
  @PostMapping("/{id}/recovery-codes/use")
  public ResponseEntity<VaultService.VaultItemView> useRecoveryCode(HttpServletRequest request, @PathVariable UUID id,
    @Valid @RequestBody UseRecoveryCodeBody body) {
    UserAccount user = RequestOwner.require(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore())
      .body(vaultService.useRecoveryCode(user, id, body.index(), body.generation()));
  }

  @DeleteMapping("/{id}")
  public Map<String, String> delete(HttpServletRequest request, @PathVariable UUID id) {
    UserAccount user = RequestOwner.require(request);
    vaultService.delete(user, id);
    return Map.of("status", "deleted");
  }

  public record CreateBody(@NotBlank @Size(max = 200) String label, @Size(max = 2000) String url,
    @Size(max = 320) String username, String password, Boolean generate, String policyId, Integer expiresInDays,
    Integer notifyBeforeDays, Instant expiresAt, @Size(max = 32) String kind, @Size(max = 36) String forItem,
    @Size(max = 4096) String itemRules) {
    /** T11: Spring's body logging and failure messages print a request object; the password must not go with it. */
    @Override
    public String toString() {
      return "CreateBody[redacted]";
    }
  }

  public record UpdateBody(@Size(max = 200) String label, @Size(max = 2000) String url,
    @Size(max = 320) String username, String password, String policyId, Integer expiresInDays, Integer notifyBeforeDays,
    Instant expiresAt, @Size(max = 32) String kind, @Size(max = 36) String forItem,
    @Size(max = 4096) String itemRules) {
    @Override
    public String toString() {
      return "UpdateBody[redacted]";
    }
  }

  /** {@code index} counts from 0 in the list as last revealed; {@code generation} is the one that reveal reported. */
  public record UseRecoveryCodeBody(@NotNull @Min(0) @Max(49) Integer index, @NotNull @Min(1) Long generation) {
  }
}
