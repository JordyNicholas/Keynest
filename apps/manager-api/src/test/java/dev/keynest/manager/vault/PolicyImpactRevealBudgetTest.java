package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.RevealBudget;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** ADR-0039 §1: each preview counts as a reveal, and one the budget refuses or cannot count reads no item. */
class PolicyImpactRevealBudgetTest {
  private final VaultHealthService health = mock(VaultHealthService.class);
  private final AccountPasswordPolicyService policies = mock(AccountPasswordPolicyService.class);
  private final RevealBudget budget = mock(RevealBudget.class);
  private final MockMvc http = MockMvcBuilders
    .standaloneSetup(new PolicyImpactController(health, new VaultHealthAdmission(), policies, budget)).build();
  private final UserAccount owner = mock(UserAccount.class);

  private int status(String[] body) throws Exception {
    var response = http.perform(post(ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW).with(request -> {
      RequestOwner.set(request, owner, SessionTransport.BEARER);
      return request;
    }).contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"default\"}")).andReturn().getResponse();
    body[0] = response.getContentAsString();
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    return response.getStatus();
  }

  @Test
  void aRefusedOrUncountedPreviewReadsNoItem() throws Exception {
    when(owner.getId()).thenReturn(UUID.randomUUID());
    String[] body = new String[1];
    when(budget.admit(any())).thenReturn(false);
    assertThat(status(body)).isEqualTo(403);
    assertThat(body[0]).isEqualTo("{\"error\":\"reveal_unlock_required\"}");
    when(budget.admit(any())).thenThrow(new RevealBudget.Unavailable());
    assertThat(status(body)).isEqualTo(503);
    assertThat(body[0]).isEqualTo("{\"error\":\"reveal_unavailable\"}");
    verify(budget, org.mockito.Mockito.times(2)).admit(any());
    verifyNoInteractions(health);
  }
}
