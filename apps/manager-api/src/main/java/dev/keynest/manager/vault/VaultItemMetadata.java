package dev.keynest.manager.vault;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;

/**
 * The details of an item that ADR-0035 §1 seals: label, URL, username, the item's own password rules and the full
 * policy ID. Sealed as a small versioned JSON document: {@code {"v":1,"label":…,"url":…,"username":…,"itemRules":…,
 * "policyId":…}}. Reading refuses any other shape, so a document this release did not write is never read loosely.
 */
record VaultItemMetadata(String label, String url, String username, String itemRules, String policyId) {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int VERSION = 1;
  private static final Set<String> FIELDS = Set.of("v", "label", "url", "username", "itemRules", "policyId");

  VaultItemMetadata {
    Objects.requireNonNull(policyId, "policyId");
  }

  /** The item's details as they are now. */
  static VaultItemMetadata of(VaultItem item) {
    return new VaultItemMetadata(item.getLabel(), item.getUrl(), item.getUsername(), item.getItemRules(),
      item.getPolicyId());
  }

  byte[] toJson() {
    ObjectNode node = JSON.createObjectNode();
    node.put("v", VERSION);
    node.put("label", label);
    node.put("url", url);
    node.put("username", username);
    node.put("itemRules", itemRules);
    node.put("policyId", policyId);
    try {
      return JSON.writeValueAsBytes(node);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("vault item metadata could not be encoded");
    }
  }

  static VaultItemMetadata fromJson(byte[] json) {
    JsonNode node;
    try {
      node = JSON.readTree(json);
    } catch (IOException e) {
      throw refused();
    }
    if (node == null || !node.isObject() || node.size() != FIELDS.size())
      throw refused();
    for (Iterator<String> names = node.fieldNames(); names.hasNext();)
      if (!FIELDS.contains(names.next()))
        throw refused();
    if (!node.get("v").isInt() || node.get("v").intValue() != VERSION)
      throw refused();
    String policyId = text(node, "policyId");
    if (policyId == null)
      throw refused();
    return new VaultItemMetadata(text(node, "label"), text(node, "url"), text(node, "username"),
      text(node, "itemRules"), policyId);
  }

  private static String text(JsonNode node, String name) {
    JsonNode value = node.get(name);
    if (value.isNull())
      return null;
    if (!value.isTextual())
      throw refused();
    return value.textValue();
  }

  private static IllegalArgumentException refused() {
    return new IllegalArgumentException("vault item metadata refused");
  }

  /** T11: never print an item's details, whatever logs this object. */
  @Override
  public String toString() {
    return "VaultItemMetadata[redacted]";
  }
}
