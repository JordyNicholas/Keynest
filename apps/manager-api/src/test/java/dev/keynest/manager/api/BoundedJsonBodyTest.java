package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class BoundedJsonBodyTest {
  private static final Map<String, Integer> FIELDS = Map.of("a", 4, "b", 8);

  private static MockHttpServletRequest request(String body) {
    var request = new MockHttpServletRequest("POST", "/fixture");
    request.setContentType("application/json; charset=UTF-8");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  private static BoundedJsonBody.Rejection rejection(MockHttpServletRequest request, int max) {
    try {
      BoundedJsonBody.read(request, max, FIELDS);
      return null;
    } catch (BoundedJsonBody.Rejected rejected) {
      assertThat(rejected.getMessage()).isEqualTo(rejected.rejection().name());
      assertThat(rejected.getCause()).isNull();
      assertThat(rejected.getStackTrace()).isEmpty();
      return rejected.rejection();
    }
  }

  @Test
  void readsDeclaredStringFieldsAndTreatsNullOrAbsentAsMissing() {
    assertThat(BoundedJsonBody.read(request("{\"a\":\"wxyz\",\"b\":null}"), 64, FIELDS))
      .containsExactly(Map.entry("a", "wxyz"));
    assertThat(BoundedJsonBody.read(request("{}"), 64, FIELDS)).isEmpty();
    assertThat(BoundedJsonBody.read(request("{\"a\":\"\\u00e9\"}"), 64, FIELDS)).containsEntry("a", "é");
  }

  @Test
  void refusesOversizedBodiesByDeclaredLengthAndByBytesRead() {
    assertThat(rejection(request("{\"a\":\"wxyz\"}"), 5)).isEqualTo(BoundedJsonBody.Rejection.TOO_LARGE);
    var undeclared = new MockHttpServletRequest("POST", "/fixture") {
      @Override
      public long getContentLengthLong() {
        return -1;
      }
    };
    undeclared.setContentType("application/json");
    undeclared.setContent("{\"a\":\"wxyz\"}".getBytes(StandardCharsets.UTF_8));
    assertThat(rejection(undeclared, 5)).isEqualTo(BoundedJsonBody.Rejection.TOO_LARGE);
    assertThat(rejection(request("{\"a\":\"wxyz\"}"), 12)).isNull();
  }

  @Test
  void refusesEverythingElseAsInvalid() {
    for (String body : new String[]{"", "null", "[]", "1", "{", "{}{}", "{\"a\":1}", "{\"a\":true}", "{\"a\":{}}",
      "{\"a\":[]}", "{\"c\":\"x\"}", "{\"a\":\"x\",\"a\":\"y\"}", "{\"a\":\"wxyzw\"}", "{'a':'x'}"})
      assertThat(rejection(request(body), 64)).as(body).isEqualTo(BoundedJsonBody.Rejection.INVALID);
    var noType = request("{}");
    noType.setContentType(null);
    assertThat(rejection(noType, 64)).isEqualTo(BoundedJsonBody.Rejection.INVALID);
    var text = request("{}");
    text.setContentType("text/plain");
    assertThat(rejection(text, 64)).isEqualTo(BoundedJsonBody.Rejection.INVALID);
    var query = request("{}");
    query.setQueryString("a=1");
    assertThat(rejection(query, 64)).as("query strings are left to the route").isNull();
  }
}
