package dev.keynest.manager.vault;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import jakarta.servlet.http.HttpServletRequest;
import dev.keynest.manager.instance.InstallationClaimLost;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0036 §3: lists the owner's items in Recently deleted and recovers one. Deleting permanently is a batch delete
 * route ({@code VaultBatchDeleteController}), with its password check.
 */
@RestController
@RequestMapping(path = ApiPaths.VAULT_RECENTLY_DELETED, produces = MediaType.APPLICATION_JSON_VALUE)
public class VaultRecentlyDeletedController {
  private final VaultRecentlyDeletedService recentlyDeleted;
  private final VaultService vault;

  public VaultRecentlyDeletedController(VaultRecentlyDeletedService recentlyDeleted, VaultService vault) {
    this.recentlyDeleted = recentlyDeleted;
    this.vault = vault;
  }

  @GetMapping
  public ResponseEntity<VaultRecentlyDeletedService.Listing> list(HttpServletRequest request) {
    UserAccount owner = RequestOwner.require(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(recentlyDeleted.list(owner));
  }

  @PostMapping("/{id}/recover")
  public ResponseEntity<VaultService.VaultItemView> recover(HttpServletRequest request, @PathVariable UUID id) {
    UserAccount owner = RequestOwner.require(request);
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(vault.recover(owner, id));
  }

  // The same answers as the Vault routes give for these refusals.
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
  @ExceptionHandler(VaultService.DuplicateItem.class)
  ResponseEntity<Map<String, String>> duplicateItem() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_DUPLICATE"));
  }
  @ExceptionHandler(InstallationClaimLost.class)
  ResponseEntity<Map<String, String>> claimLost() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "INSTANCE_CLAIM_LOST"));
  }
  @ExceptionHandler(VaultAnchorUnavailable.class)
  ResponseEntity<Map<String, String>> anchorUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ANCHOR_UNAVAILABLE"));
  }
  @ExceptionHandler(VaultItemUnavailable.class)
  ResponseEntity<Map<String, String>> itemUnavailable() {
    return ResponseEntity.status(HttpStatus.CONFLICT).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_ITEM_UNAVAILABLE"));
  }
  @ExceptionHandler(VaultWriteUncertain.class)
  ResponseEntity<Map<String, String>> writeUncertain() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VAULT_WRITE_UNCERTAIN"));
  }
}
