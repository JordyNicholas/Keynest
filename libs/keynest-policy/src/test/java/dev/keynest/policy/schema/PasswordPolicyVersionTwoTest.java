package dev.keynest.policy.schema;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.charset.CharacterClass;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Policy documents with {@code "version": 2} (ADR-0030 §1). */
class PasswordPolicyVersionTwoTest {

  private static String document(int version, String extraRules) {
    return """
      {
        "id": "site.example.v2",
        "version": %d,
        "appliesTo": ["generate", "update"],
        "rules": {
          "minLength": 8,
          "maxLength": 20,
          "requireUpper": false,
          "requireLower": false,
          "requireDigit": false,
          "requireSymbol": false,
          "minCategories": 0,
          "excludeAmbiguous": false,
          "forbidWhitespace": true,
          "forbidUsernameSubstring": true%s
        }
      }
      """.formatted(version, extraRules);
  }

  private static PasswordPolicyDocument load(String json) {
    return PasswordPolicyLoader.load(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void loadsCharacterSetsAndMaxConsecutive() {
    PasswordPolicy policy = load(document(2, """
      ,
      "characterSets": {
        "allowed": ["lower", "upper", "digit", {"custom": "-@#*()+={}/?~;,._"}],
        "required": [["lower"], ["upper"], ["digit"]]
      },
      "maxConsecutive": 3""")).toRuntimePolicy();
    assertEquals(3, policy.maxConsecutive());
    assertEquals(Set.of(CharacterClass.LOWER, CharacterClass.UPPER, CharacterClass.DIGIT),
      policy.characterRules().allowed().classes());
    assertEquals("#()*+,-./;=?@_{}~", policy.characterRules().allowed().customCharacters());
    assertEquals(3, policy.characterRules().required().size());
  }

  @Test
  void customMembersOfOneSetMerge() {
    PasswordPolicy policy = load(document(2, """
      ,
      "characterSets": {"allowed": [{"custom": "abc"}, {"custom": "cde"}]}""")).toRuntimePolicy();
    assertEquals("abcde", policy.characterRules().allowed().customCharacters());
  }

  @Test
  void refusesMoreCustomSetsThanTheLimitAcrossAllowedAndRequired() {
    String eight = """
      ,
      "characterSets": {
        "allowed": [{"custom": "a"}, {"custom": "b"}, {"custom": "c"}, {"custom": "d"}],
        "required": [[{"custom": "a"}], [{"custom": "b"}], [{"custom": "c"}], [{"custom": "d"}]]
      }""";
    assertEquals(4, load(document(2, eight)).toRuntimePolicy().characterRules().required().size());
    String nine = eight.replace("[{\"custom\": \"d\"}]]", "[{\"custom\": \"d\"}], [{\"custom\": \"e\"}]]")
      .replace("{\"custom\": \"d\"}],\n", "{\"custom\": \"d\"}, \"lower\"],\n");
    assertTrue(nine.contains("\"e\""), nine);
    PolicySchemaException error = assertThrows(PolicySchemaException.class, () -> load(document(2, nine)));
    assertTrue(error.getCause().getMessage().contains("custom character sets"), error.getCause().getMessage());
  }

  @Test
  void versionOneDocumentsCannotUseVersionTwoFields() {
    assertThrows(PolicySchemaException.class, () -> load(document(1, ",\n\"maxConsecutive\": 3")));
    assertThrows(PolicySchemaException.class,
      () -> load(document(1, ",\n\"characterSets\": {\"allowed\": [\"digit\"]}")));
  }

  @Test
  void versionTwoWithoutNewFieldsMeansWhatVersionOneMeans() {
    PasswordPolicy policy = load(document(2, "")).toRuntimePolicy();
    assertEquals(null, policy.characterRules());
    assertEquals(8, policy.minLength());
  }

  @Test
  void refusesMalformedCharacterSets() {
    // allowed is required
    assertThrows(PolicySchemaException.class,
      () -> load(document(2, ",\n\"characterSets\": {\"required\": [[\"digit\"]]}")));
    // unknown class
    assertThrows(PolicySchemaException.class,
      () -> load(document(2, ",\n\"characterSets\": {\"allowed\": [\"emoji\"]}")));
    // character outside printable ASCII
    assertThrows(PolicySchemaException.class,
      () -> load(document(2, ",\n\"characterSets\": {\"allowed\": [{\"custom\": \"äö\"}]}")));
    // empty custom set
    assertThrows(PolicySchemaException.class,
      () -> load(document(2, ",\n\"characterSets\": {\"allowed\": [{\"custom\": \"\"}]}")));
    // nine required groups
    String nine = ",\n\"characterSets\": {\"allowed\": [\"digit\"], \"required\": [" + "[\"digit\"],".repeat(8)
      + "[\"digit\"]]}";
    assertThrows(PolicySchemaException.class, () -> load(document(2, nine)));
    // nine custom sets
    String customs = ",\n\"characterSets\": {\"allowed\": [" + "{\"custom\": \"a\"},".repeat(4)
      + "{\"custom\": \"a\"}], \"required\": [" + "[{\"custom\": \"a\"}],".repeat(3) + "[{\"custom\": \"a\"}]]}";
    assertThrows(PolicySchemaException.class, () -> load(document(2, customs)));
    // run limit out of range
    assertThrows(PolicySchemaException.class, () -> load(document(2, ",\n\"maxConsecutive\": 17")));
    // a required group the allowed set excludes
    assertThrows(PolicySchemaException.class,
      () -> load(document(2, ",\n\"characterSets\": {\"allowed\": [\"digit\"], \"required\": [[\"upper\"]]}")));
  }

  @Test
  void refusesVersionThree() {
    assertThrows(PolicySchemaException.class, () -> load(document(3, "")));
  }

  @Test
  void documentationCopyOfTheSchemaMatchesTheLibrary() throws Exception {
    Path directory = Path.of("").toAbsolutePath();
    while (directory != null && !Files.isRegularFile(directory.resolve("docs/schemas/password-policy.schema.json"))) {
      directory = directory.getParent();
    }
    assertTrue(directory != null, "docs/schemas/password-policy.schema.json not found above the module");
    String docs = Files.readString(directory.resolve("docs/schemas/password-policy.schema.json"));
    String library;
    try (var in = PasswordPolicyLoader.class.getResourceAsStream(PasswordPolicyLoader.SCHEMA_RESOURCE)) {
      library = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertEquals(library, docs);
  }
}
