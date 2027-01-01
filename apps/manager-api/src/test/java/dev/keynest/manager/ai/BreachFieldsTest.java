package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR-0045 §4: only the exact shape of the schema is read from a provider. */
class BreachFieldsTest {
  static ObjectNode valid() {
    ObjectNode node = AiJson.MAPPER.createObjectNode();
    node.put("breach_notice", true);
    node.putArray("companies").add("Fernhollow");
    node.putArray("sites").add("fernhollow.example");
    node.put("year", 2026).put("month", 3).putNull("day");
    node.put("passwords", "exposed").put("payment_details", "not_exposed").put("id_numbers", "not_said")
      .put("contact_details", "exposed");
    return node;
  }

  static BreachFields read(ObjectNode node) {
    try (var credential = new ProviderCredential(AiCoreTest.KEY)) {
      return BreachFields.read(node, credential);
    }
  }

  @Test
  void theSchemasShapeIsRead() {
    assertThat(read(valid())).isEqualTo(new BreachFields(true, List.of("Fernhollow"), List.of("fernhollow.example"),
      2026, 3, null, new BreachFields.Exposed(BreachFields.Said.EXPOSED, BreachFields.Said.NOT_EXPOSED,
        BreachFields.Said.NOT_SAID, BreachFields.Said.EXPOSED)));
    assertThat(BreachFields.schema()).containsEntry("additionalProperties", false).containsEntry("required",
      BreachFields.NAMES);
  }

  static Stream<Consumer<ObjectNode>> wrong() {
    return Stream.of(node -> node.put("note", "more"), node -> node.remove("day"),
      node -> node.put("breach_notice", "true"), node -> node.put("companies", "Fernhollow"),
      node -> node.putArray("sites").add(4), node -> node.putArray("sites").add("x".repeat(101)),
      node -> node.putArray("companies").add(AiCoreTest.KEY), node -> {
        for (int i = 0; i < 21; i++)
          node.withArray("/companies").add("x" + i);
      }, node -> node.put("year", "2026"), node -> node.put("month", 3.5), node -> node.put("year", 99999999999L),
      node -> node.put("passwords", "maybe"), node -> node.putNull("id_numbers"));
  }

  @ParameterizedTest
  @MethodSource("wrong")
  void anythingElseIsRefused(Consumer<ObjectNode> change) {
    ObjectNode node = valid();
    change.accept(node);
    assertThatThrownBy(() -> read(node)).isInstanceOf(AiFailure.class).hasMessage("AI_INVALID_OUTPUT");
  }

  @Test
  void onlyTheFirstFiveNamesCount() {
    ObjectNode node = valid();
    var companies = node.putArray("companies");
    for (int i = 0; i < 8; i++)
      companies.add("Company " + i);
    assertThat(read(node).companies()).hasSize(5);
  }
}
