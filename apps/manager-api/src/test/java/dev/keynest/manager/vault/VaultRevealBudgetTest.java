package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.RevealBudget;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** ADR-0033 §2: a reveal the budget refuses, or cannot count, never opens the item. */
class VaultRevealBudgetTest {
  private final VaultService vault = mock(VaultService.class);
  private final RevealBudget budget = mock(RevealBudget.class);
  private final MockMvc http = MockMvcBuilders.standaloneSetup(new VaultController(vault, budget)).build();
  private final UserAccount owner = mock(UserAccount.class);

  private int status(String[] body) throws Exception {
    var response = http.perform(post("/api/v1/vault/items/" + UUID.randomUUID() + "/reveal").with(request -> {
      RequestOwner.set(request, owner, SessionTransport.BEARER);
      return request;
    })).andReturn().getResponse();
    body[0] = response.getContentAsString();
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    return response.getStatus();
  }

  @Test
  void aRefusedOrUncountedRevealNeverOpensTheItem() throws Exception {
    String[] body = new String[1];
    when(budget.admit(any())).thenReturn(false);
    assertThat(status(body)).isEqualTo(403);
    assertThat(body[0]).isEqualTo("{\"error\":\"reveal_unlock_required\"}");
    when(budget.admit(any())).thenThrow(new RevealBudget.Unavailable());
    assertThat(status(body)).isEqualTo(503);
    assertThat(body[0]).isEqualTo("{\"error\":\"reveal_unavailable\"}");
    verifyNoInteractions(vault);
  }
}
