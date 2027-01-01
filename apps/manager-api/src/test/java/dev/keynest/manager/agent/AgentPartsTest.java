package dev.keynest.manager.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.config.AgentToolsProperties;
import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.http.ApiPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The small strict readers that decide where an agent may be sent and what a request says (ADR-0044 §3). */
class AgentPartsTest {
  @ParameterizedTest
  @ValueSource(strings = {"https://agent.example/back", "https://agent.example:8443/back?x=1",
    "http://localhost/callback", "http://localhost:1/callback", "http://127.0.0.1:65535/", "http://[::1]:4000/cb"})
  void addressesThatMayBeListed(String address) {
    assertThat(ReturnAddress.parse(address)).isPresent();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "agent.example/back", "http://agent.example/back", "https://localhost/callback",
    "https://agent/back", "https://10.0.0.1/back", "https://[::1]/back", "https://user@agent.example/",
    "https://agent.example", "https://agent.example/#part", "https://AGENT.example/", "https://agent.example:/",
    "https://agent.example:0/", "https://agent.example:70000/", "https://agent.example\\@evil.example/",
    "https://agent.example/ x", "https://agent.example/\n", "https://ägent.example/", "javascript:alert(1)",
    "http://localhost.evil.example/", "http://127.0.0.2/", "http://2130706433/", "cursor://back/",
    "https://a..example/"})
  void addressesThatMayNot(String address) {
    assertThat(ReturnAddress.parse(address)).isEmpty();
  }

  @Test
  void onlyThePortMayDifferAndOnlyOnThisComputer() {
    var local = ReturnAddress.parse("http://localhost/callback").orElseThrow();
    assertThat(local.accepts("http://localhost:51000/callback")).isTrue();
    assertThat(local.accepts("http://127.0.0.1:51000/callback")).isFalse();
    assertThat(local.accepts("http://localhost:51000/callback/")).isFalse();
    assertThat(local.accepts("http://localhost:51000/callback?x")).isFalse();
    var web = ReturnAddress.parse("https://agent.example/back").orElseThrow();
    assertThat(web.accepts("https://agent.example/back")).isTrue();
    assertThat(web.accepts("https://agent.example:443/back")).isFalse();
    assertThat(web.accepts("https://agent.example/Back")).isFalse();
  }

  @Test
  void aFormIsReadStrictlyAndRemembersWhatWasSentTwice() {
    var fields = FormFields.parse("a=1+2&b=%C3%A9&c=&d").orElseThrow();
    assertThat(fields.get("a")).isEqualTo("1 2");
    assertThat(fields.get("b")).isEqualTo("é");
    assertThat(fields.get("c")).isNull();
    assertThat(fields.has("c")).isTrue();
    assertThat(fields.has("d")).isTrue();
    assertThat(fields.anyRepeated()).isFalse();
    assertThat(FormFields.parse("a=1&%61=2").orElseThrow().repeats("a")).isTrue();
    assertThat(fields.toString()).doesNotContain("1 2");
    for (String broken : new String[]{"a=%", "a=%4", "a=%zz", "a=%ff", "a=%00", "a=é", "a= b", null})
      assertThat(FormFields.parse(broken)).as(broken).isEmpty();
  }

  @Test
  void aNameCannotDisguiseItself() {
    assertThat(AgentConnections.name("  My \t editor ")).isEqualTo("My editor");
    for (String name : new String[]{null, "", "   ", "a\u202Eb", "a\u200Bb", "a\u0000b", "x".repeat(65)})
      assertThat(AgentConnections.name(name)).isNull();
  }

  @Test
  void onlyTheRightSecretProvesAChallenge() {
    // RFC 7636, appendix B.
    String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    String challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    assertThat(AgentSecrets.proves(verifier, challenge)).isTrue();
    assertThat(AgentSecrets.proves(verifier + "x", challenge)).isFalse();
    assertThat(AgentSecrets.proves(challenge, challenge)).isFalse();
    assertThat(AgentSecrets.proves("short", challenge)).isFalse();
    assertThat(AgentSecrets.isToken(AgentSecrets.newToken())).isTrue();
    assertThat(AgentSecrets.newToken()).isNotEqualTo(AgentSecrets.newToken());
  }

  @Test
  void agentToolsNeedBrowserSessionsAndTheirAddress() {
    var on = new AgentToolsProperties();
    on.setEnabled(true);
    var browser = new BrowserSessionProperties();
    assertThatThrownBy(() -> new AgentAddresses(on, browser)).hasMessageContaining("KEYNEST_BROWSER_ORIGIN");
    browser.setEnabled(true);
    browser.setOrigin("https://keynest.example");
    var addresses = new AgentAddresses(on, browser);
    // The path is written twice, because a use case may not import the API's list of paths.
    assertThat(addresses.resource()).isEqualTo(addresses.at(ApiPaths.MCP));
    assertThat(new AgentAddresses(new AgentToolsProperties(), new BrowserSessionProperties()).enabled()).isFalse();
  }
}
