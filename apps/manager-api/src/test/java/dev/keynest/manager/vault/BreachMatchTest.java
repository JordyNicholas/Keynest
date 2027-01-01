package dev.keynest.manager.vault;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0045 §5: which saved items belong to a breach, and how sure Keynest is. */
class BreachMatchTest {
  @ParameterizedTest
  @CsvSource(delimiter = '|', nullValues = "-", value = {
    // The site itself, a part of it, or the site it is a part of.
    "Anything|https://acme.example|SITE", "Anything|https://www.acme.example/login?x=1|SITE",
    "Anything|http://login.acme.example:8443|SITE", "Anything|ACME.example|SITE",
    // Another site that only looks like it.
    "Anything|https://notacme.example|-", "Anything|https://acme.example.evil.test|-",
    "Anything|https://evil.test/acme.example|-", "Anything|https://acme.example@evil.test|-",
    // The same name elsewhere, or only in the label.
    "Anything|https://acme.co.uk|NAME", "Anything|https://shop.acme.net|NAME", "My Acme login|-|NAME", "ACME|-|NAME",
    "acme.net|-|NAME", "acme's shop|-|NAME", "Acmeology|-|-", "Bank|-|-", "-|-|-"})
  void aSiteMatchesItselfAndItsNameOnlyPossibly(String label, String url, BreachMatch.Strength strength) {
    assertThat(new BreachMatch(List.of("acme.example"), List.of()).of(label, url)).isEqualTo(strength);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', nullValues = "-", value = {"Blue Heron, Inc.|https://blueheron.example|NAME",
    "Blue Heron Ltd|https://blue-heron.example|NAME", "Blue Heron|https://heron.example|-",
    "Booking.example|https://www.booking.example|NAME", "Booking.example|https://account.booking.net|NAME",
    "AT&T|https://att.example|NAME", "X|https://x.example|NAME", "Loja Arandela|https://www.lojaarandela.example|NAME",
    "Émile|https://xn--mile-9oa.example|NAME", "Bücher|https://bücher.example|NAME",
    "Booking.com B.V.|https://www.booking.com|NAME", "Amazon.com, Inc.|https://amazon.example|NAME",
    "Acme S.A.|https://s.example|-", "McDonald's|https://www.mcdonalds.com|NAME",
    "Macy\u2019s|https://macys.example|NAME", "Sam's Club|https://samsclub.example|NAME",
    "Ita\u00fa|https://www.itau.com.br|NAME", "L'Or\u00e9al|https://loreal.example|NAME",
    "Nestle|https://nestl\u00e9.example|NAME"})
  void aCompanyNameMatchesPossibly(String name, String url, BreachMatch.Strength strength) {
    assertThat(new BreachMatch(List.of(), List.of(name)).of("Item", url)).isEqualTo(strength);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', nullValues = "-", value = {"github.io|https://jo.github.io|NAME",
    "jo.github.io|https://github.io|NAME", "jo.github.io|https://jo.github.io/x|SITE",
    "login.hp.de|https://login.ovh.fr|-", "login.hp.de|https://hp.de|SITE", "app.box.io|My app token|-",
    "acme.co.uk|https://co.uk|-", "acme.example|Acme\u2019s|NAME"})
  void sharedPlacesAndShortNamesDontMakeSitesMatch(String site, String item, BreachMatch.Strength strength) {
    boolean url = item.startsWith("https");
    assertThat(new BreachMatch(List.of(site), List.of()).of(url ? "Item" : item, url ? item : null))
      .isEqualTo(strength);
  }

  @Test
  void aCompanyNameMatchesWholeWordsOfALabelOnly() {
    var match = new BreachMatch(List.of(), List.of("Blue Heron Group", "X"));
    assertThat(match.of("Old blue heron account", null)).isEqualTo(BreachMatch.Strength.NAME);
    assertThat(match.of("Blue and heron", null)).isNull();
    assertThat(match.of("Heron", null)).isNull();
    // A one-letter name matches only a label that is that name.
    assertThat(match.of("x", null)).isEqualTo(BreachMatch.Strength.NAME);
    assertThat(match.of("Model x notes", null)).isNull();
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"https://www.Acme.example./a|acme.example", "acme.example|acme.example",
    "www.example|www.example", "https://user:pw@acme.example:443/x|acme.example",
    "https://пример.example|xn--e1afmkfd.example"})
  void aHostIsReadFromAnAddressOrASiteName(String address, String host) {
    assertThat(BreachMatch.host(address)).isEqualTo(host);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "acme", "localhost", "192.168.1.1", "https://[::1]/", "a b.example", "-a.example",
    "a..example", "androidapp://", "acme.example or not"})
  void anythingElseIsNoHost(String address) {
    assertThat(BreachMatch.host(address)).isNull();
  }
}
