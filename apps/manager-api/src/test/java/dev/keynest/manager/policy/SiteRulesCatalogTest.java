package dev.keynest.manager.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.generate.PasswordGenerator;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-0030 §3 and §4: the pinned site list, its parse test and the link rules. */
class SiteRulesCatalogTest {
  private static final SiteRulesCatalog CATALOG = new SiteRulesCatalog();

  @Test
  void everyRuleInTheCopyParsesAndAppliesOverTheKeynestDefault() {
    PasswordPolicy defaults = PasswordPolicyLoader.loadDefault().toRuntimePolicy();
    PasswordPolicy lengthBlocklist = PasswordPolicyLoader.loadLengthBlocklist().toRuntimePolicy();
    assertThat(CATALOG.siteCount()).isGreaterThan(400);
    List<String> failed = new ArrayList<>();
    PasswordGenerator generator = new PasswordGenerator();
    for (SiteRulesCatalog.Site site : CATALOG.sites().values()) {
      for (PasswordPolicy account : List.of(defaults, lengthBlocklist)) {
        try {
          PasswordPolicy policy = site.rules().toPolicy(CATALOG.policyId(site), account).policy();
          assertThat(policy.id()).hasSizeLessThanOrEqualTo(120);
          String generated = generator.generate(policy);
          if (!PasswordValidator.validate(generated, policy, null).valid())
            failed.add(site.domain() + " (generated password refused)");
        } catch (IllegalArgumentException impossible) {
          failed.add(site.domain() + " over " + account.id() + ": " + impossible.getMessage());
        }
      }
    }
    assertThat(failed).isEmpty();
  }

  @Test
  void recordsTheUpstreamCommitAndDate() {
    assertThat(CATALOG.commit()).matches("[0-9a-f]{40}");
    assertThat(CATALOG.dataset()).matches("\\d{4}-\\d{2}-\\d{2}");
    SiteRulesCatalog.Site apple = CATALOG.find("https://appleid.apple.com/account").orElseThrow();
    assertThat(CATALOG.policyId(apple)).isEqualTo("keynest.site." + apple.domain() + "." + CATALOG.dataset());
    assertThat(SiteRulesCatalog.isSitePolicyId(CATALOG.policyId(apple))).isTrue();
    assertThat(SiteRulesCatalog.isSitePolicyId("keynest.default.v1")).isFalse();
  }

  @Test
  void findsTheHostOrAParentDomainForHttpsOnly() {
    String listed = CATALOG.sites().keySet().stream()
      .filter(domain -> domain.chars().filter(c -> c == '.').count() == 1).sorted().findFirst().orElseThrow();
    assertThat(CATALOG.find("https://" + listed + "/login")).map(SiteRulesCatalog.Site::domain).hasValue(listed);
    assertThat(CATALOG.find("https://www.login." + listed.toUpperCase() + "./x")).map(SiteRulesCatalog.Site::domain)
      .hasValue(listed);
    assertThat(CATALOG.find("https://user:pass@" + listed + ":8443/")).isPresent();
    assertThat(CATALOG.find("http://" + listed + "/")).isEmpty();
    assertThat(CATALOG.find("https://not-" + listed + "/")).isEmpty();
    assertThat(CATALOG.find("https://" + listed + ".example.test/")).isEmpty();
    assertThat(CATALOG.find(null)).isEmpty();
    assertThat(CATALOG.find("")).isEmpty();
  }

  @Test
  void hostRulesRefuseAddressesSchemesAndSingleLabels() {
    assertThat(SiteRulesCatalog.httpsHost("https://Example.COM./path?q=1")).isEqualTo("example.com");
    assertThat(SiteRulesCatalog.httpsHost(" https://a.example.com ")).isEqualTo("a.example.com");
    for (String refused : new String[]{"http://example.com", "ftp://example.com", "https://localhost/",
      "https://192.168.1.10/", "https://10.0.0.1:8443/", "https://[::1]/", "https://[2001:db8::1]/",
      "javascript:alert(1)", "https://exa mple.com/", "https://ex_ample.com/", "https://-bad.example.com/",
      "example.com", "//example.com/", "https:///path", "https://bücher.example/", "https://1.2.3/"}) {
      assertThat(SiteRulesCatalog.httpsHost(refused)).as(refused).isNull();
      assertThat(CATALOG.changePasswordUrl(refused)).as(refused).isNull();
    }
    assertThat(SiteRulesCatalog.httpsHost("https://" + "a".repeat(SiteRulesCatalog.MAX_URL_LENGTH) + ".com")).isNull();
  }

  @Test
  void changePasswordLinkComesFromTheCopyOrTheWellKnownAddress() {
    assertThat(CATALOG.changePasswordUrl("https://www.23andme.com/login"))
      .isEqualTo("https://you.23andme.com/user/edit/password/");
    assertThat(CATALOG.changePasswordUrl("https://accounts.unlisted-example.org/sign-in"))
      .isEqualTo("https://accounts.unlisted-example.org/.well-known/change-password");
    assertThat(CATALOG.changePasswordUrl("https://Unlisted-Example.org.:8443/"))
      .isEqualTo("https://unlisted-example.org/.well-known/change-password");
    // Links come from the copy for the host itself only: a shared parent such as gov.br does not send every
    // government site to one page.
    assertThat(CATALOG.changePasswordUrl("https://gov.br/"))
      .isEqualTo("https://acesso.gov.br/area-cidadao/#/alterarSenha");
    assertThat(CATALOG.changePasswordUrl("https://sei.agricultura.gov.br/login"))
      .isEqualTo("https://sei.agricultura.gov.br/.well-known/change-password");
  }

  @Test
  void aChangedCopyStopsTheStart(@TempDir Path dir) throws IOException {
    Path copy = Files.createDirectories(dir.resolve(SiteRulesCatalog.DIRECTORY));
    for (String file : List.of(SiteRulesCatalog.RULES_FILE, SiteRulesCatalog.CHANGE_URLS_FILE,
      SiteRulesCatalog.SOURCE_FILE))
      Files.write(copy.resolve(file), resource(file));
    assertThat(new SiteRulesCatalog(loader(dir)).siteCount()).isEqualTo(CATALOG.siteCount());

    String rules = new String(resource(SiteRulesCatalog.RULES_FILE), StandardCharsets.UTF_8);
    Files.writeString(copy.resolve(SiteRulesCatalog.RULES_FILE), rules.replaceFirst("minlength: \\d+", "minlength: 4"));
    assertThatThrownBy(() -> new SiteRulesCatalog(loader(dir))).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("does not match its recorded digest");
  }

  @Test
  void anUnreadableRuleOrAPlainHttpLinkStopsTheStart(@TempDir Path dir) throws Exception {
    Path copy = Files.createDirectories(dir.resolve(SiteRulesCatalog.DIRECTORY));
    write(copy, Map.of("example.com", "{\"password-rules\": \"minlength: 8; required: nonsense;\"}"),
      Map.of("example.com", "\"https://example.com/settings\""));
    assertThatThrownBy(() -> new SiteRulesCatalog(loader(dir))).isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("could not be read for example.com");

    write(copy, Map.of("example.com", "{\"password-rules\": \"minlength: 8;\", \"exact-domain-match-only\": true}"),
      Map.of("example.com", "\"https://example.com/settings\""));
    assertThatThrownBy(() -> new SiteRulesCatalog(loader(dir))).hasMessageContaining("unexpected shape");

    write(copy, Map.of("example.com", "{\"password-rules\": \"minlength: 8;\"}"),
      Map.of("example.com", "\"http://example.com/settings\""));
    assertThatThrownBy(() -> new SiteRulesCatalog(loader(dir))).hasMessageContaining("not an https link");

    write(copy, Map.of("example.com", "{\"password-rules\": \"minlength: 8;\"}"),
      Map.of("example.com", "\"https://example.com/settings\""));
    writeRaw(copy,
      "{\"example.com\": {\"password-rules\": \"minlength: 20;\"},"
        + " \"example.com\": {\"password-rules\": \"minlength: 8;\"}}",
      "{\"example.com\": \"https://example.com/settings\"}");
    assertThatThrownBy(() -> new SiteRulesCatalog(loader(dir))).hasMessageContaining("could not be read");

    write(copy, Map.of("example.com", "{\"password-rules\": \"minlength: 8;\"}"),
      Map.of("example.com", "\"https://example.com/settings\""));
    SiteRulesCatalog small = new SiteRulesCatalog(loader(dir));
    assertThat(small.find("https://www.example.com/")).isPresent();
    assertThat(small.changePasswordUrl("https://www.example.com/")).isEqualTo("https://example.com/settings");
  }

  private static void write(Path copy, Map<String, String> rules, Map<String, String> urls) throws Exception {
    writeRaw(copy, json(rules), json(urls));
  }

  private static void writeRaw(Path copy, String rules, String urls) throws Exception {
    byte[] rulesFile = rules.getBytes(StandardCharsets.UTF_8);
    byte[] urlsFile = urls.getBytes(StandardCharsets.UTF_8);
    Files.write(copy.resolve(SiteRulesCatalog.RULES_FILE), rulesFile);
    Files.write(copy.resolve(SiteRulesCatalog.CHANGE_URLS_FILE), urlsFile);
    Files.writeString(copy.resolve(SiteRulesCatalog.SOURCE_FILE),
      "commit=0000000000000000000000000000000000000000\ndate=2026-01-01\npassword-rules.json.sha256=" + sha(rulesFile)
        + "\nchange-password-URLs.json.sha256=" + sha(urlsFile) + "\n");
  }

  private static String json(Map<String, String> entries) {
    StringBuilder out = new StringBuilder("{");
    entries.forEach(
      (key, value) -> out.append(out.length() > 1 ? "," : "").append('"').append(key).append("\":").append(value));
    return out.append('}').toString();
  }

  private static String sha(byte[] bytes) throws Exception {
    return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static ClassLoader loader(Path dir) throws IOException {
    return new URLClassLoader(new URL[]{dir.toUri().toURL()}, null);
  }

  private static byte[] resource(String file) throws IOException {
    try (InputStream in = SiteRulesCatalogTest.class.getClassLoader()
      .getResourceAsStream(SiteRulesCatalog.DIRECTORY + file)) {
      return in.readAllBytes();
    }
  }
}
