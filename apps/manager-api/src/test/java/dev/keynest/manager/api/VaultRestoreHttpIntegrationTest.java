package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.vault.*;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class VaultRestoreHttpIntegrationTest {
  @org.springframework.beans.factory.annotation.Autowired
  dev.keynest.manager.testing.TestAccounts accounts;

  private static final String ACCOUNT = "Synthetic account passphrase!42",
    PHRASE = "Synthetic portable backup passphrase";
  private static final ObjectMapper JSON = new ObjectMapper();
  @Autowired
  MockMvc mvc;
  @Autowired
  AuthService auth;
  @Autowired
  dev.keynest.manager.auth.PasswordChangeService passwordChanges;
  @Autowired
  VaultService vault;
  @Autowired
  VaultExportSnapshots exports;
  @Autowired
  VaultItemRepository items;
  @Autowired
  EncryptedVaultBackup backups;
  @Autowired
  JdbcTemplate jdbc;
  @MockitoSpyBean
  PasswordHashingService passwords;
  private String bearer, encoded;
  private UUID receiver;
  @BeforeEach
  void setup() {
    String sourceToken = "Bearer "
      + accounts.register("restore-source-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token();
    var source = auth.requireUser(sourceToken);
    vault.create(source,
      new VaultService.CreateVaultItemRequest("Synthetic item", null, null, null, true, null, 90, 14));
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, java.util.List.of());
    var payload = exports.preparePayloadForVerifiedUser(source, selection,
      exports.preview(source, selection).snapshot());
    try {
      encoded = Base64.getEncoder().encodeToString(backups.encrypt(payload, PHRASE.toCharArray()));
    } finally {
      payload.removeAll();
    }
    bearer = "Bearer "
      + accounts.register("restore-receiver-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token();
    receiver = auth.requireUser(bearer).getId();
  }
  @Test
  void previewsAndAppliesExactlyOnceWithNoStoreAndNoPlaintextResponse() throws Exception {
    String plan = preview(bearer);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
    var request = apply(plan);
    org.mockito.Mockito.clearInvocations(passwords);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(request.toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.restoredCount").value(1))
      .andExpect(header().string("Cache-Control", "no-store"));
    var work = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
    org.mockito.Mockito.verify(passwords).verifyAndClear(work.capture(), org.mockito.ArgumentMatchers.any(),
      org.mockito.ArgumentMatchers.anyString());
    assertThat(work.getValue().kind()).isEqualTo(PasswordHashingService.Kind.OWNER);
    assertThat(work.getValue().ownerId()).isEqualTo(receiver);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).hasSize(1);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(request.toString()))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PLAN_INVALID"));
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).hasSize(1);
  }
  @Test
  void wrongPasswordDoesNotConsumeThePlanButChangedFileDoes() throws Exception {
    String plan = preview(bearer);
    mvc
      .perform(
        post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
          .content(apply(plan).put("accountPassword", "wrong synthetic password").toString()))
      .andExpect(status().isForbidden());
    byte[] changed = Base64.getDecoder().decode(encoded);
    changed[changed.length - 1] ^= 1;
    mvc
      .perform(
        post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
          .content(apply(plan).put("file", Base64.getEncoder().encodeToString(changed)).toString()))
      .andExpect(status().isConflict());
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString())).andExpect(status().isConflict());
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
  }

  @Test
  void repeatedFileReviewReportsAllDuplicatesAndApplyIsAnAuthenticatedNoOp() throws Exception {
    String first = preview(bearer);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(first).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.restoredCount").value(1))
      .andExpect(jsonPath("$.skippedCount").value(0));
    byte[] response = mvc
      .perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(body().toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.itemCount").value(1))
      .andExpect(jsonPath("$.newItemCount").value(0)).andExpect(jsonPath("$.skippedCount").value(1)).andReturn()
      .getResponse().getContentAsByteArray();
    String plan = JSON.readTree(response).path("planId").textValue();
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.restoredCount").value(0))
      .andExpect(jsonPath("$.skippedCount").value(1)).andExpect(header().string("Cache-Control", "no-store"));
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).hasSize(1);
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString())).andExpect(status().isConflict());
  }

  @Test
  void selectedUpdateIsBoundToReviewRequiresConfirmationAndPreservesTheExistingIdentity() throws Exception {
    String first = preview(bearer);
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(apply(first).toString())).andExpect(status().isOk());
    var user = auth.requireUser(bearer);
    UUID id = items.findByUserIdOrderByUpdatedAtDesc(receiver).getFirst().getId();
    String originalSecret = vault.reveal(user, id).password();
    vault.update(user, id,
      new VaultService.UpdateVaultItemRequest(null, null, null, "aB2#mangoC3$deF4%", null, null, null));
    var reviewBody = body();
    reviewBody.putArray("decisions").addObject().put("sourceIndex", 0).put("action", "update").put("targetId",
      id.toString());
    String plan = selectedReview(reviewBody);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString()))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("RESTORE_SELECTION_INVALID"));
    assertThat("aB2#mangoC3$deF4%".equals(vault.reveal(user, id).password())).isTrue();
    plan = selectedReview(reviewBody);
    var tampered = apply(plan).put("confirmUpdates", true);
    tampered.putArray("decisions").addObject().put("sourceIndex", 0).put("action", "add");
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(tampered.toString())).andExpect(status().isBadRequest());
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(plan).put("confirmUpdates", true).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.restoredCount").value(0))
      .andExpect(jsonPath("$.updatedCount").value(1));
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).hasSize(1);
    assertThat(originalSecret.equals(vault.reveal(user, id).password())).isTrue();
  }

  private String selectedReview(ObjectNode body) throws Exception {
    byte[] response = mvc
      .perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.newItemCount").value(0))
      .andExpect(jsonPath("$.updatedItemCount").value(1)).andExpect(jsonPath("$.entries[0].password").doesNotExist())
      .andExpect(jsonPath("$.entries[0].matches[0].password").doesNotExist()).andReturn().getResponse()
      .getContentAsByteArray();
    return JSON.readTree(response).path("planId").textValue();
  }
  @Test
  void passwordChangeRequiresANewReviewBoundToTheReplacementSession() throws Exception {
    String oldPlan = preview(bearer);
    String nextPassword = "New synthetic account passphrase!42";
    String replacement = "Bearer "
      + passwordChanges.change(bearer, ACCOUNT.toCharArray(), nextPassword.toCharArray()).token();
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(oldPlan).toString()))
      .andExpect(status().isUnauthorized());
    mvc
      .perform(
        post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", replacement).contentType(MediaType.APPLICATION_JSON)
          .content(apply(oldPlan).put("accountPassword", nextPassword).toString()))
      .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("RESTORE_PLAN_INVALID"));
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
    String fresh = preview(replacement);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", replacement)
        .contentType(MediaType.APPLICATION_JSON).content(apply(fresh).put("accountPassword", nextPassword).toString()))
      .andExpect(status().isOk());
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).hasSize(1);
  }

  @Test
  void anotherOwnerCannotUseThePlan() throws Exception {
    String plan = preview(bearer);
    String other = "Bearer "
      + accounts.register("restore-other-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token();
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", other)
      .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString())).andExpect(status().isConflict());
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(auth.requireUser(other).getId())).isEmpty();
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
  }
  @Test
  void differentSessionAndCredentialEpochCannotApplyAnOldPreview() throws Exception {
    String plan = preview(bearer);
    String email = auth.requireUser(bearer).getEmail();
    String second = "Bearer " + auth.login(email, ACCOUNT).token();
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", second)
      .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString())).andExpect(status().isConflict());
    String nextPassword = "Different synthetic account passphrase!42";
    jdbc.update("update users set password_hash = ? where id = ?",
      passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), nextPassword), receiver);
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(apply(plan).put("accountPassword", nextPassword).toString()))
      .andExpect(status().isConflict());
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
  }
  @Test
  void revocationAfterReauthenticationPreventsAllWrites() throws Exception {
    String plan = preview(bearer);
    doAnswer(call -> {
      boolean result = (boolean) call.callRealMethod();
      auth.logout(bearer);
      return result;
    }).when(passwords).verifyAndClear(any(), any(), anyString());
    mvc.perform(post(ApiPaths.VAULT_RESTORE_APPLY).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(apply(plan).toString())).andExpect(status().isUnauthorized());
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
  }
  @Test
  void malformedDuplicateQueryAndOversizedBodiesFailClosedAndDoNotPoisonAdmission() throws Exception {
    for (String invalid : new String[]{"{}",
      "{\"file\":\"AA==\",\"file\":\"AA==\",\"backupPassphrase\":\"Synthetic long passphrase\"}",
      body().put("unknown", "value").toString(), body().toString() + "{}"}) {
      mvc
        .perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).header("Authorization", bearer)
          .contentType(MediaType.APPLICATION_JSON).content(invalid))
        .andExpect(status().isBadRequest()).andExpect(header().string("Cache-Control", "no-store"));
    }
    mvc.perform(post(ApiPaths.VAULT_RESTORE_PREVIEW + "?file=no").header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(body().toString())).andExpect(status().isBadRequest());
    mvc
      .perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).header("Authorization", bearer)
        .contentType(MediaType.APPLICATION_JSON).content(new byte[VaultRestoreRequest.MAX_BYTES + 1]))
      .andExpect(status().isPayloadTooLarge());
    mvc.perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).contentType(MediaType.APPLICATION_JSON).content(body().toString()))
      .andExpect(status().isUnauthorized());
    preview(bearer);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver)).isEmpty();
  }
  private String preview(String token) throws Exception {
    byte[] response = mvc
      .perform(post(ApiPaths.VAULT_RESTORE_PREVIEW).header("Authorization", token)
        .contentType(MediaType.APPLICATION_JSON).content(body().toString()))
      .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.itemCount").value(1)).andExpect(jsonPath("$.snapshot").doesNotExist()).andReturn()
      .getResponse().getContentAsByteArray();
    return JSON.readTree(response).path("planId").textValue();
  }
  private ObjectNode body() {
    return JSON.createObjectNode().put("file", encoded).put("backupPassphrase", PHRASE);
  }
  private ObjectNode apply(String plan) {
    return body().put("accountPassword", ACCOUNT).put("planId", plan);
  }
}
