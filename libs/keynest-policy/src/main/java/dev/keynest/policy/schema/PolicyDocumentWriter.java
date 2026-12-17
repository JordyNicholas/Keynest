package dev.keynest.policy.schema;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyOperation;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Objects;

/**
 * Writes a policy as a Keynest JSON policy document (ADR-0030 §6). A policy with character sets or a run limit is
 * written as version 2; any other policy as version 1, so older readers still load it. The result loads back through
 * {@link PasswordPolicyLoader} to the same rules.
 */
public final class PolicyDocumentWriter {

  private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  private PolicyDocumentWriter() {
  }

  /**
   * The document for {@code policy}.
   *
   * @param policy      the rules to write; its ID becomes the document ID
   * @param description the document description
   * @param appliesTo   operations the document applies to; at least one
   * @return the document as a JSON tree
   * @throws IllegalArgumentException when the policy has no document form: an expiry above 3650 days, or more custom
   *                                  character sets than a document may hold
   */
  public static ObjectNode write(PasswordPolicy policy, String description, List<PolicyOperation> appliesTo) {
    Objects.requireNonNull(policy, "policy");
    Objects.requireNonNull(description, "description");
    if (appliesTo == null || appliesTo.isEmpty()) {
      throw new IllegalArgumentException("appliesTo needs at least one operation");
    }
    boolean versionTwo = policy.characterRules() != null || policy.maxConsecutive() != null;
    ObjectNode document = MAPPER.createObjectNode();
    document.put("id", policy.id());
    document.put("version", versionTwo ? 2 : 1);
    document.put("description", description);
    ArrayNode operations = document.putArray("appliesTo");
    appliesTo.stream().distinct().forEach(operation -> operations.add(operation.wireValue()));
    ObjectNode rules = document.putObject("rules");
    rules.put("minLength", policy.minLength());
    rules.put("maxLength", policy.maxLength());
    rules.put("requireUpper", policy.requireUpper());
    rules.put("requireLower", policy.requireLower());
    rules.put("requireDigit", policy.requireDigit());
    rules.put("requireSymbol", policy.requireSymbol());
    rules.put("minCategories", policy.minCategories());
    rules.put("excludeAmbiguous", policy.excludeAmbiguous());
    rules.put("forbidWhitespace", policy.forbidWhitespace());
    rules.put("forbidUsernameSubstring", policy.forbidUsernameSubstring());
    if (policy.maxAgeDays() != null) {
      rules.put("maxAgeDays", policy.maxAgeDays());
    }
    if (!policy.bannedSubstrings().isEmpty()) {
      ArrayNode banned = rules.putArray("bannedSubstrings");
      policy.bannedSubstrings().stream().distinct().forEach(banned::add);
    }
    if (!policy.bannedRegexes().isEmpty()) {
      ArrayNode banned = rules.putArray("bannedRegexes");
      policy.bannedRegexes().stream().distinct().forEach(banned::add);
    }
    if (policy.characterRules() != null) {
      rules.set("characterSets", characterSets(policy.characterRules()));
    }
    if (policy.maxConsecutive() != null) {
      rules.put("maxConsecutive", policy.maxConsecutive());
    }
    try {
      PasswordPolicyLoader.load(new ByteArrayInputStream(MAPPER.writeValueAsBytes(document)));
    } catch (PolicySchemaException | JsonProcessingException e) {
      throw new IllegalArgumentException("policy has no valid document form: " + rootMessage(e), e);
    }
    return document;
  }

  /** {@link #write} as indented JSON text. */
  public static String writeString(PasswordPolicy policy, String description, List<PolicyOperation> appliesTo) {
    try {
      return MAPPER.writeValueAsString(write(policy, description, appliesTo));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("policy document could not be written", e);
    }
  }

  /**
   * The version 2 {@code characterSets} value for {@code characterRules}: class names and one custom member per set,
   * in canonical order.
   */
  public static ObjectNode characterSets(CharacterRules characterRules) {
    Objects.requireNonNull(characterRules, "characterRules");
    ObjectNode sets = MAPPER.createObjectNode();
    sets.set("allowed", members(characterRules.allowed()));
    if (!characterRules.required().isEmpty()) {
      ArrayNode required = sets.putArray("required");
      characterRules.required().forEach(group -> required.add(members(group)));
    }
    return sets;
  }

  private static String rootMessage(Throwable error) {
    Throwable cause = error;
    while (cause.getCause() != null) {
      cause = cause.getCause();
    }
    return cause == error ? error.getMessage() : error.getMessage() + ": " + cause.getMessage();
  }

  private static ArrayNode members(CharacterSet set) {
    ArrayNode members = MAPPER.createArrayNode();
    for (CharacterClass characterClass : CharacterClass.values()) {
      if (set.classes().contains(characterClass)) {
        members.add(characterClass.wireName());
      }
    }
    if (!set.customCharacters().isEmpty()) {
      members.addObject().put("custom", set.customCharacters());
    }
    return members;
  }
}
