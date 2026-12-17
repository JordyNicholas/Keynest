package dev.keynest.policy.schema;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyOperation;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Policy documents written from policies (ADR-0030 §6). */
class PolicyDocumentWriterTest {

  private static final List<PolicyOperation> ALL = List.of(PolicyOperation.values());

  private static PasswordPolicy roundTrip(PasswordPolicy policy) {
    String json = PolicyDocumentWriter.writeString(policy, "test", ALL);
    return PasswordPolicyLoader.load(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))).toRuntimePolicy();
  }

  private static void assertSameRules(PasswordPolicy expected, PasswordPolicy actual) {
    assertEquals(expected.id(), actual.id());
    assertEquals(expected.minLength(), actual.minLength());
    assertEquals(expected.maxLength(), actual.maxLength());
    assertEquals(expected.requireUpper(), actual.requireUpper());
    assertEquals(expected.requireLower(), actual.requireLower());
    assertEquals(expected.requireDigit(), actual.requireDigit());
    assertEquals(expected.requireSymbol(), actual.requireSymbol());
    assertEquals(expected.minCategories(), actual.minCategories());
    assertEquals(expected.excludeAmbiguous(), actual.excludeAmbiguous());
    assertEquals(expected.forbidWhitespace(), actual.forbidWhitespace());
    assertEquals(expected.forbidUsernameSubstring(), actual.forbidUsernameSubstring());
    assertEquals(expected.maxAgeDays(), actual.maxAgeDays());
    assertEquals(expected.bannedSubstrings(), actual.bannedSubstrings());
    assertEquals(expected.bannedRegexes(), actual.bannedRegexes());
    assertEquals(expected.characterRules(), actual.characterRules());
    assertEquals(expected.maxConsecutive(), actual.maxConsecutive());
  }

  @Test
  void writesTheDefaultPolicyAsVersionOne() {
    PasswordPolicy policy = PasswordPolicy.defaultPolicy();
    ObjectNode document = PolicyDocumentWriter.write(policy, "Default", List.of(PolicyOperation.GENERATE));
    assertEquals(1, document.get("version").asInt());
    assertEquals("generate", document.get("appliesTo").get(0).asText());
    assertFalse(document.get("rules").has("characterSets"));
    assertSameRules(policy, roundTrip(policy));
  }

  @Test
  void writesCharacterSetsAndRunLimitsAsVersionTwo() {
    CharacterSet allowed = CharacterSet.of(List.of(CharacterClass.LOWER, CharacterClass.DIGIT), "-_!");
    PasswordPolicy policy = PasswordPolicy.builder().id("site.example.com").minLength(10).maxLength(24)
      .requireUpper(false).requireSymbol(false).minCategories(0).excludeAmbiguous(false).maxAgeDays(null)
      .bannedSubstrings(List.of("example", "example")).bannedRegexes(List.of())
      .characterRules(new CharacterRules(allowed,
        List.of(CharacterSet.of(List.of(CharacterClass.DIGIT), ""), CharacterSet.of(List.of(), "-_!"))))
      .maxConsecutive(2).build();
    ObjectNode document = PolicyDocumentWriter.write(policy, "Site", ALL);
    assertEquals(2, document.get("version").asInt());
    ObjectNode sets = (ObjectNode) document.get("rules").get("characterSets");
    assertEquals("[\"lower\",\"digit\",{\"custom\":\"!-_\"}]", sets.get("allowed").toString());
    assertEquals("[[\"digit\"],[{\"custom\":\"!-_\"}]]", sets.get("required").toString());
    assertEquals(1, document.get("rules").get("bannedSubstrings").size());
    PasswordPolicy loaded = roundTrip(policy);
    assertEquals(List.of("example"), loaded.bannedSubstrings());
    assertEquals(policy.characterRules(), loaded.characterRules());
    assertEquals(2, loaded.maxConsecutive());
    assertNull(loaded.maxAgeDays());
  }

  @Test
  void writesARunLimitAloneAsVersionTwo() {
    PasswordPolicy preset = PasswordPolicyLoader.loadLengthBlocklist().toRuntimePolicy();
    ObjectNode document = PolicyDocumentWriter.write(preset, "Preset", ALL);
    assertEquals(2, document.get("version").asInt());
    assertFalse(document.get("rules").has("characterSets"));
    assertSameRules(preset, roundTrip(preset));
  }

  @Test
  void refusesPoliciesWithNoDocumentForm() {
    PasswordPolicy longExpiry = PasswordPolicy.builder().id("site.example.com").maxAgeDays(36500).build();
    IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
      () -> PolicyDocumentWriter.write(longExpiry, "Too long", ALL));
    assertTrue(error.getMessage().contains("no valid document form"), error.getMessage());
    assertThrows(IllegalArgumentException.class,
      () -> PolicyDocumentWriter.write(PasswordPolicy.defaultPolicy(), "None", List.of()));
    assertThrows(IllegalArgumentException.class,
      () -> PolicyDocumentWriter.write(PasswordPolicy.defaultPolicy(), "None", null));
  }

  @Test
  void lengthBlocklistPresetMatchesTheAdr() {
    PasswordPolicyDocument document = PasswordPolicyLoader.loadLengthBlocklist();
    assertEquals("keynest.length-blocklist.v1", document.id());
    assertEquals(2, document.version());
    PasswordPolicy policy = document.toRuntimePolicy();
    assertEquals(15, policy.minLength());
    assertEquals(128, policy.maxLength());
    assertFalse(policy.requireUpper() || policy.requireLower() || policy.requireDigit() || policy.requireSymbol());
    assertEquals(0, policy.minCategories());
    assertFalse(policy.forbidWhitespace());
    assertFalse(policy.excludeAmbiguous());
    assertTrue(policy.forbidUsernameSubstring());
    assertNull(policy.maxAgeDays());
    assertNull(policy.characterRules());
    assertEquals(4, policy.maxConsecutive());
    assertTrue(policy.bannedSubstrings().isEmpty());
    assertTrue(dev.keynest.policy.PasswordValidator.validate("correct horse battery", policy).valid());
    assertFalse(dev.keynest.policy.PasswordValidator.validate("correct horse aaaaa", policy).valid());
  }

  @Test
  void characterSetsRoundTripThroughTheSchemaCheckedReader() {
    CharacterRules rules = new CharacterRules(CharacterSet.of(List.of(CharacterClass.UPPER), "#"),
      List.of(CharacterSet.of(List.of(), "#")));
    ObjectNode sets = PolicyDocumentWriter.characterSets(rules);
    assertEquals("{\"allowed\":[\"upper\",{\"custom\":\"#\"}],\"required\":[[{\"custom\":\"#\"}]]}", sets.toString());
    assertEquals(rules, PasswordPolicyLoader.characterRules(sets));
    ObjectNode allowedOnly = PolicyDocumentWriter.characterSets(new CharacterRules(rules.allowed(), List.of()));
    assertFalse(allowedOnly.has("required"));
  }

  @Test
  void schemaCheckedReaderRefusesWhatAPolicyFileCouldNotHold() {
    com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String broken : List.of("{\"allowed\":[\"emoji\"]}", "{\"allowed\":[42]}", "{\"required\":[[\"digit\"]]}",
      "{\"allowed\":[{\"custom\":\"\"}]}", "{\"allowed\":[{\"other\":\"a\"}]}",
      "{\"allowed\":[\"digit\"],\"extra\":true}", "{\"allowed\":[" + "{\"custom\":\"a\"},".repeat(4)
        + "{\"custom\":\"a\"}],\"required\":[" + "[{\"custom\":\"a\"}],".repeat(3) + "[{\"custom\":\"a\"}]]}")) {
      assertThrows(PolicySchemaException.class, () -> PasswordPolicyLoader.characterRules(mapper.readTree(broken)),
        broken);
    }
  }
}
