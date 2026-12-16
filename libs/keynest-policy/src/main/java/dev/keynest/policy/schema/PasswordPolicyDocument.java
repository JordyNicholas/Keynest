package dev.keynest.policy.schema;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyOperation;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Parsed password-policy document (JSON). Source of truth for generate/create/update/rotate.
 */
@JsonIgnoreProperties(ignoreUnknown = false)
public final class PasswordPolicyDocument {

  private String id;
  private int version;
  private String description;
  private List<String> appliesTo;
  private Rules rules;

  public String id() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public int version() {
    return version;
  }

  public void setVersion(int version) {
    this.version = version;
  }

  public String description() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public List<String> appliesTo() {
    return appliesTo;
  }

  public void setAppliesTo(List<String> appliesTo) {
    this.appliesTo = appliesTo;
  }

  public Rules rules() {
    return rules;
  }

  public void setRules(Rules rules) {
    this.rules = rules;
  }

  public Set<PolicyOperation> operations() {
    EnumSet<PolicyOperation> ops = EnumSet.noneOf(PolicyOperation.class);
    if (appliesTo != null) {
      for (String value : appliesTo) {
        ops.add(PolicyOperation.fromWire(value));
      }
    }
    return Set.copyOf(ops);
  }

  public boolean supports(PolicyOperation operation) {
    return operations().contains(operation);
  }

  public PasswordPolicy toRuntimePolicy() {
    Objects.requireNonNull(rules, "rules");
    return PasswordPolicy.builder().id(id).minLength(rules.minLength).maxLength(rules.maxLength)
      .requireUpper(rules.requireUpper).requireLower(rules.requireLower).requireDigit(rules.requireDigit)
      .requireSymbol(rules.requireSymbol).minCategories(rules.minCategories).excludeAmbiguous(rules.excludeAmbiguous)
      .forbidWhitespace(rules.forbidWhitespace).forbidUsernameSubstring(rules.forbidUsernameSubstring)
      .maxAgeDays(rules.maxAgeDays)
      .bannedSubstrings(rules.bannedSubstrings == null ? List.of() : rules.bannedSubstrings)
      .bannedRegexes(rules.bannedRegexes == null ? List.of() : rules.bannedRegexes)
      .characterRules(characterRules(rules.characterSets)).maxConsecutive(rules.maxConsecutive).build();
  }

  /** Most custom sets in one document, across the allowed set and the required groups. */
  public static final int MAX_CUSTOM_SETS = 8;

  private static CharacterRules characterRules(CharacterSets sets) {
    if (sets == null) {
      return null;
    }
    if (sets.allowed == null) {
      throw new IllegalArgumentException("characterSets.allowed is required");
    }
    int[] customSets = {0};
    CharacterSet allowed = characterSet(sets.allowed, customSets);
    List<CharacterSet> required = new ArrayList<>();
    if (sets.required != null) {
      for (List<JsonNode> group : sets.required) {
        required.add(characterSet(group, customSets));
      }
    }
    if (customSets[0] > MAX_CUSTOM_SETS) {
      throw new IllegalArgumentException("at most " + MAX_CUSTOM_SETS + " custom character sets");
    }
    return new CharacterRules(allowed, required);
  }

  private static CharacterSet characterSet(List<JsonNode> members, int[] customSets) {
    List<CharacterClass> classes = new ArrayList<>();
    StringBuilder custom = new StringBuilder();
    for (JsonNode member : members) {
      if (member.isTextual()) {
        classes.add(CharacterClass.fromWire(member.asText()));
      } else {
        String characters = member.path("custom").asText("");
        characters.chars().filter(c -> custom.indexOf(String.valueOf((char) c)) < 0)
          .forEach(c -> custom.append((char) c));
        customSets[0]++;
      }
    }
    return CharacterSet.of(classes, custom.toString());
  }

  @JsonIgnoreProperties(ignoreUnknown = false)
  public static final class Rules {
    public int minLength;
    public int maxLength;
    public boolean requireUpper;
    public boolean requireLower;
    public boolean requireDigit;
    public boolean requireSymbol;
    public int minCategories;
    public boolean excludeAmbiguous;
    public boolean forbidWhitespace;
    public boolean forbidUsernameSubstring;
    public Integer maxAgeDays;
    public List<String> bannedSubstrings;
    public List<String> bannedRegexes;
    public CharacterSets characterSets;
    public Integer maxConsecutive;
  }

  /** Version 2 {@code rules.characterSets}: class names (strings) and {@code {"custom": "..."}} members. */
  @JsonIgnoreProperties(ignoreUnknown = false)
  public static final class CharacterSets {
    private List<JsonNode> allowed;
    private List<List<JsonNode>> required;

    public void setAllowed(List<JsonNode> allowed) {
      this.allowed = allowed == null ? null : List.copyOf(allowed);
    }

    public void setRequired(List<List<JsonNode>> required) {
      this.required = required == null ? null : required.stream().map(List::copyOf).toList();
    }
  }
}
