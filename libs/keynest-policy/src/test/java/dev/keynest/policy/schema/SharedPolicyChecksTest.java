package dev.keynest.policy.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared policy checks that the browser checks also run (ADR-0030 step 2), so both sides give the same answers.
 */
class SharedPolicyChecksTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void javaChecksMatchTheSharedVectors() throws IOException {
    JsonNode vectors;
    try (InputStream in = SharedPolicyChecksTest.class.getResourceAsStream("/vectors/password-policy-checks.json")) {
      assertNotNull(in, "shared vectors missing");
      vectors = MAPPER.readTree(in);
    }
    int checked = 0;
    for (JsonNode vector : vectors.get("cases")) {
      ObjectNode rules = vectors.get("defaults").deepCopy();
      rules.setAll((ObjectNode) vector.get("policy"));
      ObjectNode document = MAPPER.createObjectNode();
      document.put("id", "shared.vector");
      document.put("version", 2);
      document.putArray("appliesTo").add("generate");
      document.set("rules", rules);
      PasswordPolicy policy = PasswordPolicyLoader.load(new ByteArrayInputStream(MAPPER.writeValueAsBytes(document)))
        .toRuntimePolicy();
      String username = vector.path("username").asText(null);
      for (JsonNode check : vector.get("checks")) {
        String password = check.get("password").asText();
        Set<String> expected = new HashSet<>();
        check.get("violations").forEach(code -> expected.add(code.asText()));
        Set<String> actual = new HashSet<>(PasswordValidator.validate(password, policy, username).violations());
        assertEquals(expected, actual, vector.get("name").asText() + ": " + password);
        checked++;
      }
    }
    assertTrue(checked >= 20, "too few shared checks: " + checked);
  }
}
