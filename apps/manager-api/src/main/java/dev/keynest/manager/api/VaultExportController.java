package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.vault.VaultExportFailure;
import dev.keynest.manager.vault.VaultExportSnapshots;
import dev.keynest.manager.vault.VaultExportService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import static dev.keynest.manager.vault.VaultExportFailure.Code.*;

@RestController
public class VaultExportController {
  private final AuthService auth;
  private final VaultExportService exports;

  public VaultExportController(AuthService auth, VaultExportService exports) {
    this.auth = auth;
    this.exports = exports;
  }

  @PostMapping(path = ApiPaths.VAULT_EXPORT_PREVIEW, produces = MediaType.APPLICATION_JSON_VALUE)
  public VaultExportSnapshots.Preview preview(HttpServletRequest request) {
    // #413 slice 7: a CSRF-checked browser session uses the typed browser path with its own fresh session checks.
    var browser = RequestOwner.browserSession(request);
    if (browser != null)
      try (var body = VaultExportRequest.read(request, false)) {
        return exports.previewBrowser(browser, body.selection);
      }
    String authorization = authorization(request);
    UserAccount owner = auth.requireUser(authorization);
    try (var body = VaultExportRequest.read(request, false)) {
      return exports.previewBearer(authorization, owner, body.selection);
    }
  }

  @PostMapping(ApiPaths.VAULT_EXPORT_DOWNLOAD)
  public void download(HttpServletRequest request, HttpServletResponse response) throws IOException {
    VaultExportService.Output output = file -> {
      response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
      response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"keynest-vault.keynest\"");
      response.setContentLengthLong(file.length);
      response.getOutputStream().write(file);
    };
    var browser = RequestOwner.browserSession(request);
    if (browser != null) {
      try (var body = VaultExportRequest.read(request, true)) {
        exports.downloadBrowser(browser, body.selection, body.snapshot, body.accountPassword, body.backupPassphrase,
          output);
      }
      return;
    }
    String authorization = authorization(request);
    UserAccount initial = auth.requireUser(authorization);
    try (var body = VaultExportRequest.read(request, true)) {
      exports.downloadBearer(authorization, initial, body.selection, body.snapshot, body.accountPassword,
        body.backupPassphrase, output);
    }
  }

  private static String authorization(HttpServletRequest request) {
    var headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
    if (headers.size() != 1)
      throw new VaultExportFailure(EXPORT_SESSION_REQUIRED);
    return headers.getFirst();
  }

  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> sessionOrCapacity(ResponseStatusException failure) {
    return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.getStatusCode().value() == 503 ? "EXPORT_BUSY" : "EXPORT_SESSION_REQUIRED"));
  }

  @ExceptionHandler(VaultExportFailure.class)
  ResponseEntity<Map<String, String>> failure(VaultExportFailure failure) {
    int status = switch (failure.code()) {
      case EXPORT_SESSION_REQUIRED -> 401;
      case EXPORT_REAUTH_FAILED -> 403;
      case EXPORT_SELECTION_UNAVAILABLE -> 404;
      case EXPORT_CHANGED -> 409;
      case EXPORT_REQUEST_TOO_LARGE, EXPORT_LIMIT_EXCEEDED -> 413;
      case EXPORT_EMPTY -> 422;
      case EXPORT_BUSY, EXPORT_DATA_UNAVAILABLE -> 503;
      default -> 400;
    };
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
      .body(Map.of("code", failure.code().name()));
  }
}
