package dev.keynest.manager.vault;

import java.net.IDN;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * ADR-0045 §5: which saved items belong to the sites and companies of a breach. Keynest has no list of which domains
 * belong together, so it says how sure it is: {@link Strength#SITE} for the site itself, a part of it or the site it is a
 * part of, and {@link Strength#NAME} when only the name is the same, which the owner has to judge.
 */
final class BreachMatch {
  /** How an item matched. */
  enum Strength {
    SITE, NAME
  }

  private static final Pattern HOST = Pattern
    .compile("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z][a-z0-9-]{0,61}[a-z0-9]");
  private static final int MAX_HOST = 253;
  private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*://");
  /** Ends of company names that say what kind of company it is, not which. */
  private static final Set<String> COMPANY_FORMS = Set.of("inc", "incorporated", "llc", "llp", "ltd", "limited", "plc",
    "corp", "corporation", "co", "company", "gmbh", "ag", "sa", "se", "nv", "bv", "ltda", "pty", "group", "holdings");
  /** What comes before a country's ending where companies register under it, as in {@code acme.co.uk}. */
  private static final Set<String> REGISTRIES = Set.of("co", "com", "net", "org", "gov", "edu", "ac", "or", "ne", "go",
    "gob", "gouv", "mil", "ltd", "plc", "nom", "web", "info", "biz", "ind", "inf", "art", "sch", "nhs");
  /** Places where anyone can have a site of their own, so two sites there need not belong together. */
  private static final Set<String> HOSTING = Set.of("github.io", "gitlab.io", "vercel.app", "netlify.app",
    "herokuapp.com", "blogspot.com", "wordpress.com", "web.app", "firebaseapp.com", "pages.dev", "workers.dev",
    "onrender.com", "azurewebsites.net", "cloudfront.net", "myshopify.com", "wixsite.com");
  /** A name shorter than this is compared with whole names only, never looked for inside a label. */
  private static final int MIN_NAME = 3;

  private final List<String> sites;
  private final List<List<String>> names = new ArrayList<>();
  private final Set<String> brands = new java.util.HashSet<>();

  /** @param sites host names from {@link #host}, and {@code names} as typed or read from the notice */
  BreachMatch(List<String> sites, List<String> names) {
    this.sites = List.copyOf(sites);
    sites.forEach(site -> brands.add(brand(site)));
    for (String name : names) {
      List<String> words = words(name);
      if (words.isEmpty())
        continue;
      for (List<String> form : List.of(words, words(name, true))) {
        this.names.add(form);
        brands.add(String.join("", form));
      }
      // A company that calls itself by its site's name, such as "Booking.com B.V.".
      for (String word : name.strip().split("[\\s,]+")) {
        String host = host(word);
        if (host != null && !COMPANY_FORMS.contains(brand(host)))
          brands.add(brand(host));
      }
    }
  }

  /** How an item with this label and address matches, or {@code null} when it doesn't. */
  Strength of(String label, String url) {
    String host = host(url);
    if (host != null) {
      for (String site : sites) {
        if (host.equals(site) || !HOSTING.contains(site) && host.endsWith("." + site)
          || !HOSTING.contains(host) && !registry(host) && site.endsWith("." + host))
          return Strength.SITE;
      }
      if (brands.contains(brand(host)))
        return Strength.NAME;
    }
    List<String> labelWords = words(label);
    List<String> written = words(label, true);
    String whole = String.join("", labelWords);
    // The label of an item without an address is often the site's name itself.
    String labelHost = label == null ? null : host(label.strip());
    if (!whole.isEmpty() && (brands.contains(whole) || brands.contains(String.join("", written)))
      || labelHost != null && brands.contains(brand(labelHost)))
      return Strength.NAME;
    for (List<String> name : names) {
      if (String.join("", name).length() >= MIN_NAME && (contains(labelWords, name) || contains(written, name)))
        return Strength.NAME;
    }
    for (String brand : brands) {
      if (brand.length() >= MIN_NAME && (labelWords.contains(brand) || written.contains(brand)))
        return Strength.NAME;
    }
    return null;
  }

  private static boolean contains(List<String> label, List<String> name) {
    for (int from = 0; from + name.size() <= label.size(); from++) {
      if (label.subList(from, from + name.size()).equals(name))
        return true;
    }
    return false;
  }

  /**
   * The host name in an address, in lower case and without {@code www.}: from a whole address or a bare site name, with
   * or without a path. {@code null} for anything else, such as an IP address or a name with no dot.
   */
  static String host(String address) {
    if (address == null || address.isBlank() || address.length() > 2_048)
      return null;
    String host = SCHEME.matcher(address.strip()).replaceFirst("");
    for (char end : new char[]{'/', '?', '#', '\\'}) {
      int at = host.indexOf(end);
      if (at >= 0)
        host = host.substring(0, at);
    }
    host = host.substring(host.lastIndexOf('@') + 1);
    int port = host.indexOf(':');
    if (port >= 0)
      host = host.substring(0, port);
    while (host.endsWith("."))
      host = host.substring(0, host.length() - 1);
    try {
      host = IDN.toASCII(host).toLowerCase(Locale.ROOT);
    } catch (IllegalArgumentException notAName) {
      return null;
    }
    if (host.startsWith("www.") && host.indexOf('.', 4) > 0)
      host = host.substring(4);
    return host.length() <= MAX_HOST && HOST.matcher(host).matches() ? host : null;
  }

  /** Whether a host name is only an ending that companies register under, such as {@code co.uk}. */
  static boolean registry(String host) {
    String[] parts = host.split("\\.");
    return parts.length == 2 && parts[1].length() == 2 && REGISTRIES.contains(parts[0]);
  }

  /**
   * The part of a host name that is the company's own: {@code acme} in {@code login.acme.com} and {@code acme.co.uk}, in
   * its own letters. It only ever makes a possible match.
   */
  static String brand(String host) {
    String[] parts = unaccented(IDN.toUnicode(host)).split("\\.");
    int at = parts.length - 2;
    if (at > 0 && REGISTRIES.contains(parts[at]) && parts[parts.length - 1].length() == 2)
      at--;
    return parts[at].replace("-", "");
  }

  /** Letters without their accents, because a site's name often leaves them out: "itau" for "Ita\u00fa". */
  private static String unaccented(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("(?<=\\p{IsLatin})\\p{M}+", "");
  }

  /** The words of a name in lower case, without signs and without what kind of company it is at the end. */
  static List<String> words(String name) {
    return words(name, false);
  }

  /** @param written whether "Macy's" gives "macys", as its site is called, and not "macy", as people also write it */
  private static List<String> words(String name, boolean written) {
    if (name == null)
      return List.of();
    List<String> words = new ArrayList<>();
    String plain = unaccented(name.toLowerCase(Locale.ROOT));
    if (!written)
      plain = plain.replaceAll("['\\u2019]s\\b", "");
    plain = plain.replaceAll("['\\u2019.]", "");
    for (String word : plain.split("[^\\p{L}\\p{N}]+")) {
      if (!word.isEmpty())
        words.add(word);
    }
    while (words.size() > 1 && COMPANY_FORMS.contains(words.getLast()))
      words.removeLast();
    return List.copyOf(words);
  }
}
