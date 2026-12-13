package dev.keynest.manager.vault;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.RequestOwner;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.Errors;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(produces = MediaType.APPLICATION_JSON_VALUE)
public class VaultQueryController {
  private final VaultQueryService queries;

  public VaultQueryController(VaultQueryService queries) {
    this.queries = queries;
  }

  /** Runs before handler argument binding, including malformed-body/validation failures. */
  @ModelAttribute
  void noStore(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Pragma", "no-cache");
  }

  @GetMapping(ApiPaths.VAULT_OVERVIEW)
  public VaultQueryService.Overview overview(HttpServletRequest request) {
    // Bearer or, when enabled, CSRF-checked browser cookie; resolved once by central authentication (#413).
    return queries.overview(RequestOwner.require(request));
  }

  @PostMapping(ApiPaths.VAULT_SEARCH)
  public VaultQueryService.SearchPage search(HttpServletRequest request,
    @Valid @RequestBody VaultQueryService.SearchRequest body, Errors errors) {
    // Handle rejected values locally so framework validation logs cannot include search metadata.
    if (errors.hasErrors())
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Vault search options");
    return queries.search(RequestOwner.require(request), body);
  }

  /** ADR-0025: the rollback anchor could not check the listed items. */
  @ExceptionHandler(VaultAnchorUnavailable.class)
  ResponseEntity<java.util.Map<String, String>> anchorUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
      .body(java.util.Map.of("code", "VAULT_ANCHOR_UNAVAILABLE"));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<java.util.Map<String, String>> unreadableBody() {
    return ResponseEntity.badRequest().cacheControl(CacheControl.noStore())
      .body(java.util.Map.of("code", "INVALID_VAULT_QUERY"));
  }

}
