package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.config.AiProperties;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** ADR-0042 §4: what an operator may write for a server of their own, and what happens to a wrong one. */
@ExtendWith(OutputCaptureExtension.class)
class OwnServerTest {
  static AiProperties.OwnServerSettings settings(String name, String url, String model, String network, String key) {
    var settings = new AiProperties.OwnServerSettings();
    settings.setName(name);
    settings.setUrl(url);
    settings.setModel(model);
    settings.setNetwork(network);
    settings.setKey(key);
    return settings;
  }

  private static OwnServer read(String url, String network, String key) throws OwnServer.Wrong {
    return OwnServer.read(2, settings("Home", url, "qwen3:8b", network, key));
  }

  @ParameterizedTest
  @CsvSource({"http://ollama:11434/v1,http://ollama:11434/v1", "http://Ollama:11434/v1/,http://ollama:11434/v1",
    "HTTPS://models.home.arpa,https://models.home.arpa:443", "http://192.168.1.20/v1,http://192.168.1.20:80/v1",
    "http://[fd12:3456::1]:8000/openai/v1.0,http://[fd12:3456::1]:8000/openai/v1.0",
    "http://127.0.0.1:1234/v1,http://127.0.0.1:1234/v1"})
  void readsAPrivateServer(String url, String base) throws Exception {
    OwnServer server = read(url, "private", "none");
    assertThat(server.base()).hasToString(base);
    assertThat(server.network()).isEqualTo(ServerNetwork.PRIVATE);
    assertThat(server.needsKey()).isFalse();
    assertThat(server.id()).as("users see it, so it says nothing of the address").isEqualTo("custom-place-2");
    assertThat(server.toString()).isEqualTo("OwnServer[" + server.id() + "]");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "ollama:11434", "ftp://ollama/v1", "file:///etc/passwd", "http:///v1",
    "http://user@ollama/v1", "http://user:pass@ollama/v1", "http://ollama/v1?x=1", "http://ollama/v1?",
    "http://ollama/v1#x", "http://ollama/a/../b", "http://ollama/..", "http://ollama/a..b", "http://ollama/%2e%2e/x",
    "http://ollama//v1", "http://ollama/v 1", "http://ollama/v1;x", "http://ollama:0/v1", "http://ollama:99999/v1",
    "http://ol_lama/v1", "http://169.254.169.254/latest", "http://100.100.100.200/v1", "http://8.8.8.8/v1",
    "http://0.0.0.0:11434/v1", "http://2130706433/v1", "http://127.1/v1", "http://[::]/v1",
    "http://[fe80::1%25eth0]/v1", "http://[fd00:ec2::254]/v1", "http://ollama/v1\nHost: x"})
  void refusesAnAddressThatIsNotAPlainPrivateOne(String url) {
    assertThatThrownBy(() -> read(url, "private", "none")).isInstanceOf(OwnServer.Wrong.class).hasMessage("URL");
  }

  @Test
  void aPublicServerNeedsHttpsAndAKey() throws Exception {
    assertThat(read("https://models.example/v1", "public", "user").network()).isEqualTo(ServerNetwork.PUBLIC);
    assertThatThrownBy(() -> read("http://models.example/v1", "public", "user")).hasMessage("URL");
    assertThatThrownBy(() -> read("https://10.0.0.1/v1", "public", "user")).hasMessage("URL");
    assertThatThrownBy(() -> read("https://models.example/v1", "public", "none")).hasMessage("KEY");
  }

  @Test
  void aKeyNeverGoesOverPlainHttpExceptOnThisMachine() throws Exception {
    for (String here : List.of("http://localhost:1234/v1", "http://127.0.0.1:1234/v1", "http://[::1]:1234/v1",
      "https://models.home.arpa/v1"))
      assertThat(read(here, "private", "user").needsKey()).isTrue();
    for (String away : List.of("http://ollama:11434/v1", "http://192.168.1.20/v1", "http://localhost.example/v1"))
      assertThatThrownBy(() -> read(away, "private", "user")).hasMessage("KEY");
  }

  @Test
  void namesTheSettingThatIsMissingOrWrong() {
    String url = "http://ollama:11434/v1";
    assertThatThrownBy(() -> read(url, "", "none")).hasMessage("NETWORK");
    assertThatThrownBy(() -> read(url, "home", "none")).hasMessage("NETWORK");
    assertThatThrownBy(() -> read(url, "private", "")).hasMessage("KEY");
    assertThatThrownBy(() -> read(url, "private", "secret-value")).hasMessage("KEY");
    for (String name : List.of("", " ", "x".repeat(41), "a\nb", "a\u202Eb"))
      assertThatThrownBy(() -> OwnServer.read(2, settings(name, url, "m", "private", "none"))).hasMessage("NAME");
    for (String model : List.of("", "a b", "-a", "gpt-oss:120b-cloud", "kimi-k2:cloud", "x-CLOUD", "m".repeat(129)))
      assertThatThrownBy(() -> OwnServer.read(2, settings("Home", url, model, "private", "none"))).hasMessage("MODEL");
  }

  @Test
  void withKeysTheIdFollowsTheAddressAndTheModelAndNothingElse() throws Exception {
    String first = keyed("Home", "https://ollama:11434/v1", "qwen3:8b");
    assertThat(first).matches("custom-[0-9a-f]{25}").hasSize(32);
    assertThat(keyed("Other name", "https://OLLAMA:11434/v1/", "qwen3:8b")).isEqualTo(first);
    assertThat(keyed("Home", "https://ollama:11435/v1", "qwen3:8b")).isNotEqualTo(first);
    assertThat(keyed("Home", "https://ollama:11434/v1", "qwen3:4b")).isNotEqualTo(first);
  }

  private static String keyed(String name, String url, String model) throws Exception {
    return OwnServer.read(2, settings(name, url, model, "private", "user")).id();
  }

  @Test
  void aVeryLongAddressIsAWrongSettingAndNotAnError() {
    for (String url : List.of("http://ollama" + "/a".repeat(5000), "http://ollama/" + "a".repeat(5000)))
      assertThatThrownBy(() -> read(url, "private", "none")).isInstanceOf(OwnServer.Wrong.class).hasMessage("URL");
  }

  @Test
  void offersTheGoodOnesAndLogsTheOthersWithoutTheirValues(CapturedOutput output) {
    var properties = new AiProperties();
    properties.setOwnServers(List.of(settings("Good", "http://good-host/v1", "m", "private", "none"),
      settings("Bad", "http://secret-host/v1?token=abc", "m", "private", "none"),
      settings("Again", "http://GOOD-host:80/v1", "m", "private", "none"), settings("", "", "", "", ""),
      settings("Last", "https://last-host/v1", "m", "public", "user")));
    assertThat(OwnServers.read(properties)).containsOnlyNulls();
    assertThat(output).doesNotContain("KEYNEST_AI_CUSTOM");
    properties.setEnabled(true);
    var servers = OwnServers.read(properties);
    assertThat(servers).hasSize(5).extracting(server -> server == null ? null : server.name()).containsExactly("Good",
      null, null, null, "Last");
    assertThat(output).contains("KEYNEST_AI_CUSTOM_1_URL is missing or not allowed")
      .contains("KEYNEST_AI_CUSTOM_2 has the same address and model").doesNotContain("KEYNEST_AI_CUSTOM_3")
      .doesNotContain("secret-host", "token", "good-host", "last-host");
  }

  @Test
  void theFivePlacesAlwaysHaveDifferentIdsAndAnEmptyOneIsNeverOffered() {
    var read = new OwnServers.Read(Arrays.asList(new OwnServer[5]));
    var providers = java.util.stream.IntStream.range(0, 5).mapToObj(read::provider).toList();
    assertThat(providers).extracting(AiProvider::id).doesNotHaveDuplicates().allMatch(Objects::nonNull);
    assertThat(providers).noneMatch(AiProvider::configured);
    assertThatThrownBy(() -> providers.getFirst().suggestRules("text", ProviderCredential.none()))
      .hasMessage("AI_UNAVAILABLE");
  }
}
