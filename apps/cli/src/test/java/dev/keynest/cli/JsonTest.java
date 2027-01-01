package dev.keynest.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {
  @Test
  void readsWhatTheServerSends() throws Json.Malformed {
    assertEquals(Map.of("a", List.of(Map.of("n", "v\"\\/\b\f\n\r\té😀"))),
      Json.read(" {\"a\" : [ {\"n\":\"v\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\\ud83d\\ude00\"} ] }\n"));
    assertEquals(Arrays.asList(true, false, null, -1.5e2, 0.0), Json.read("[true,false,null,-1.5e2,0]"));
    assertEquals(Map.of(), Json.read("{}"));
    assertEquals(List.of(), Json.read("[]"));
  }

  @Test
  void refusesAnythingElse() {
    for (String wrong : List.of("", " ", "{", "[1,]", "{\"a\":1,}", "{\"a\":1,\"a\":2}", "{a:1}", "\"a", "\"\\x\"",
      "\"\\u12g4\"", "\"a\nb\"", "01", "1.", "--1", "nul", "truex", "{} {}", "[".repeat(50) + "]".repeat(50),
      "<html></html>", "\"\\u１２３４\"", "\"\\u12"))
      assertThrows(Json.Malformed.class, () -> Json.read(wrong), wrong);
  }
}
