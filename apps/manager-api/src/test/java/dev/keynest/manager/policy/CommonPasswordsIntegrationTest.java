package dev.keynest.manager.policy;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** ADR-0030 §5: with an operator file set, the length-and-blocklist preset refuses its passwords everywhere it checks. */
@SpringBootTest
@AutoConfigureMockMvc
class CommonPasswordsIntegrationTest {
  private static final String COMMON = "correcthorsebatterystaple";
  /** Meets the Keynest default (16+, four types, no look-alike characters), so it can be saved before the owner switches to the preset. */
  private static final String SAVED_EARLIER = "Crypt-Badger-Waves-Starry-7#";
  /** Meets devstore.cn's own rules (exactly 12 characters, ADR-0030 §3). */
  private static final String SITE = "Kq7#Zt9!mW2$";
  private static final Path FILE = listFile();

  @Autowired
  MockMvc mvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  CommonPasswords common;

  @DynamicPropertySource
  static void list(DynamicPropertyRegistry registry) {
    registry.add("keynest.password-policy.common-passwords-file", FILE::toString);
  }

  @Test
  void thePresetRefusesListedPasswordsAndTheDefaultDoesNot() throws Exception {
    org.assertj.core.api.Assertions.assertThat(common.size()).isEqualTo(3);
    String other = session();
    check(other, COMMON).andExpect(jsonPath("$.violations", not(hasItem(PasswordChecks.COMMON_PASSWORD))));

    String owner = session();
    String earlier = com.jayway.jsonpath.JsonPath.read(
      item(owner, SAVED_EARLIER).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    mvc.perform(put(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", owner)
      .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"length-blocklist\"}")).andExpect(status().isOk());

    check(owner, "CorrectHorseBatteryStaple").andExpect(jsonPath("$.valid", is(false)))
      .andExpect(jsonPath("$.violations", hasItem(PasswordChecks.COMMON_PASSWORD)));
    check(owner, "a long passphrase nobody listed").andExpect(jsonPath("$.valid", is(true)));
    item(owner, COMMON).andExpect(status().isBadRequest())
      .andExpect(jsonPath("$.violations", hasItem(PasswordChecks.COMMON_PASSWORD)));
    String kept = com.jayway.jsonpath.JsonPath.read(item(owner, "a long passphrase nobody listed")
      .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.id");
    // Rotating to a listed password is refused too, and so is one for a website with its own rules.
    mvc
      .perform(put(ApiPaths.VAULT_ITEMS + "/" + kept).header("Authorization", owner)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"CORRECTHORSEBATTERYSTAPLE\"}"))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.violations", hasItem(PasswordChecks.COMMON_PASSWORD)));
    mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Store\",\"url\":\"https://devstore.cn\",\"password\":\"" + SITE + "\"}"))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.violations", hasItem(PasswordChecks.COMMON_PASSWORD)));
    mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", other).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Store\",\"url\":\"https://devstore.cn\",\"password\":\"" + SITE + "\"}"))
      .andExpect(status().isOk());
    mvc.perform(post(ApiPaths.VAULT_HEALTH).header("Authorization", owner)).andExpect(status().isOk())
      .andExpect(jsonPath("$.failsCurrentRules[0].id", is(earlier)))
      .andExpect(jsonPath("$.failsCurrentRules[0].violations", hasItem(PasswordChecks.COMMON_PASSWORD)));
  }

  private ResultActions check(String owner, String password) throws Exception {
    return mvc.perform(post(ApiPaths.TOOLS_VALIDATE).header("Authorization", owner)
      .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"" + password + "\"}"))
      .andExpect(status().isOk());
  }

  private ResultActions item(String owner, String password) throws Exception {
    return mvc.perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
      .content("{\"label\":\"Example\",\"password\":\"" + password + "\"}"));
  }

  private String session() {
    return "Bearer " + accounts.register(UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }

  private static Path listFile() {
    try {
      Path file = Files.createTempFile("keynest-common-passwords", ".txt");
      file.toFile().deleteOnExit();
      Files.writeString(file, COMMON + "\n" + SAVED_EARLIER.toUpperCase(java.util.Locale.ROOT) + "\n" + SITE + "\n",
        StandardCharsets.UTF_8);
      return file;
    } catch (IOException failed) {
      throw new UncheckedIOException(failed);
    }
  }
}
