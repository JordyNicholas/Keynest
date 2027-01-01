package dev.keynest.manager.policy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The pinned copy of two site lists from apple/password-manager-resources (ADR-0030 §3, §4): the password rules some
 * sites publish, and the page where each site lets people change their password. Both files ship inside the Manager
 * API; Keynest makes no network call for them. The copy is checked against the digests in {@code source.properties}
 * and every rule is parsed when the API starts, so a changed or unreadable copy stops the start instead of serving
 * rules nobody reviewed.
 */
@Component
public final class SiteRulesCatalog {
  static final String DIRECTORY = "site-rules/";
  static final String RULES_FILE = "password-rules.json";
  static final String CHANGE_URLS_FILE = "change-password-URLs.json";
  static final String SOURCE_FILE = "source.properties";
  /** Longest item URL the lookup reads; the Vault keeps at most this many characters. */
  public static final int MAX_URL_LENGTH = 2_048;
  private static final String POLICY_ID_PREFIX = "keynest.site.";
  /** Keeps {@code keynest.site.<domain>.<date>} within the 120 characters a Vault item stores for its policy ID. */
  static final int MAX_DOMAIN_LENGTH = 96;
  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
  private static final Pattern DOMAIN = Pattern
    .compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");
  private static final Pattern NUMERIC_LABEL = Pattern.compile("\\d+");

  private final String dataset;
  private final String commit;
  private final Map<String, Site> sites;
  private final Map<String, String> changePasswordUrls;

  public SiteRulesCatalog() {
    this(SiteRulesCatalog.class.getClassLoader());
  }

  SiteRulesCatalog(ClassLoader resources) {
    byte[] source = read(resources, SOURCE_FILE);
    Properties record = new Properties();
    try {
      record.load(new StringReader(new String(source, StandardCharsets.UTF_8)));
    } catch (IOException unreadable) {
      throw new IllegalStateException("Site rules record could not be read", unreadable);
    }
    this.dataset = require(record, "date");
    this.commit = require(record, "commit");
    if (!DATE.matcher(dataset).matches()) {
      throw new IllegalStateException("Site rules record has no valid date");
    }
    byte[] rulesFile = checked(resources, record, RULES_FILE);
    byte[] urlsFile = checked(resources, record, CHANGE_URLS_FILE);
    this.sites = parseRules(rulesFile);
    this.changePasswordUrls = parseChangeUrls(urlsFile);
  }

  /** The date of the upstream commit the copy came from, as recorded with it. */
  public String dataset() {
    return dataset;
  }

  public String commit() {
    return commit;
  }

  /** Number of sites with published rules in the copy. */
  public int siteCount() {
    return sites.size();
  }

  /** Every site with rules, for the parse test. */
  Map<String, Site> sites() {
    return sites;
  }

  /**
   * The site rules for an item URL: the host itself, then each parent domain down to two labels. Empty for a URL that
   * is not {@code https}, has an IP address or a host with no dot, or whose host is not in the copy.
   */
  public java.util.Optional<Site> find(String url) {
    String host = httpsHost(url);
    if (host == null) {
      return java.util.Optional.empty();
    }
    for (String candidate : candidates(host)) {
      Site site = sites.get(candidate);
      if (site != null) {
        return java.util.Optional.of(site);
      }
    }
    return java.util.Optional.empty();
  }

  /**
   * The change-password link for an item URL (ADR-0030 §4): the page from the copy when it has the host itself (or the
   * host without a leading {@code www.}), otherwise {@code https://<host>/.well-known/change-password}; {@code null}
   * when the URL is not {@code https}, has an IP address or a host with no dot. Unlike rules, links do not come from a
   * parent domain: the copy lists shared parents such as {@code gov.br}, and a link should stay on the item's own site
   * unless the copy names that site. Keynest never fetches the link.
   */
  public String changePasswordUrl(String url) {
    String host = httpsHost(url);
    if (host == null) {
      return null;
    }
    String page = changePasswordUrls.get(host);
    if (page == null && host.startsWith("www.")) {
      page = changePasswordUrls.get(host.substring(4));
    }
    return page != null ? page : "https://" + host + "/.well-known/change-password";
  }

  /**
   * Whether this text is one plain lower-case host name (ADR-0044 §1): at least two labels, at most 253 characters, no
   * scheme, path, port or IP address.
   */
  public static boolean isPlainHost(String text) {
    return text != null && text.length() <= 253 && DOMAIN.matcher(text).matches()
      && java.util.Arrays.stream(text.split("\\.")).allMatch(label -> label.length() <= 63)
      && text.equals(httpsHost("https://" + text));
  }

  /** The change-password page the copy lists for this host, or {@code null}; unlike the item link, never a guess. */
  public String listedChangePasswordPage(String host) {
    String page = changePasswordUrls.get(host);
    return page != null || !host.startsWith("www.") ? page : changePasswordUrls.get(host.substring(4));
  }

  /** The policy ID an item saved under a site's rules records: {@code keynest.site.<domain>.<dataset date>}. */
  public String policyId(Site site) {
    return POLICY_ID_PREFIX + site.domain() + "." + dataset;
  }

  /** Whether a stored policy ID names site rules from any copy. */
  public static boolean isSitePolicyId(String policyId) {
    return policyId != null && policyId.startsWith(POLICY_ID_PREFIX);
  }

  /**
   * The lower-case host of an {@code https} URL, without a trailing dot; {@code null} for any other scheme, an IP
   * address, a host with no dot, a host that is not plain ASCII letters, digits and hyphens, or a URL that does not
   * parse.
   */
  public static String httpsHost(String url) {
    if (url == null || url.isBlank() || url.length() > MAX_URL_LENGTH) {
      return null;
    }
    URI uri;
    try {
      uri = new URI(url.strip());
    } catch (URISyntaxException notAUrl) {
      return null;
    }
    if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
      return null;
    }
    String host = uri.getHost().toLowerCase(Locale.ROOT);
    if (host.endsWith(".")) {
      host = host.substring(0, host.length() - 1);
    }
    if (host.startsWith("[") || !DOMAIN.matcher(host).matches()) {
      return null;
    }
    String last = host.substring(host.lastIndexOf('.') + 1);
    if (NUMERIC_LABEL.matcher(last).matches()) {
      // An IPv4 address, or something shaped like one: no top-level domain is all digits.
      return null;
    }
    return host;
  }

  private static List<String> candidates(String host) {
    List<String> names = new java.util.ArrayList<>();
    String name = host;
    while (name.indexOf('.') > 0) {
      names.add(name);
      name = name.substring(name.indexOf('.') + 1);
    }
    return names;
  }

  private static Map<String, Site> parseRules(byte[] file) {
    Map<String, JsonNode> entries = readJson(file, new TypeReference<>() {
    });
    Map<String, Site> parsed = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> entry : entries.entrySet()) {
      String domain = domain(entry.getKey());
      JsonNode text = entry.getValue().get("password-rules");
      if (text == null || !text.isTextual() || entry.getValue().size() != 1) {
        // An entry with other keys (such as exact-domain-match-only) needs a reviewed code change first.
        throw new IllegalStateException("Site rules entry has an unexpected shape: " + domain);
      }
      PasswordRulesParser.Parsed rules;
      try {
        rules = PasswordRulesParser.parse(text.asText());
      } catch (IllegalArgumentException unreadable) {
        throw new IllegalStateException("Site rules could not be read for " + domain, unreadable);
      }
      parsed.put(domain, new Site(domain, text.asText(), rules.rules(), rules.notes()));
    }
    return Map.copyOf(parsed);
  }

  private static Map<String, String> parseChangeUrls(byte[] file) {
    Map<String, String> entries = readJson(file, new TypeReference<>() {
    });
    Map<String, String> parsed = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : entries.entrySet()) {
      String domain = domain(entry.getKey());
      String page = entry.getValue();
      if (page == null || page.length() > MAX_URL_LENGTH || httpsHost(page) == null) {
        throw new IllegalStateException("Change-password page is not an https link for " + domain);
      }
      parsed.put(domain, page);
    }
    return Map.copyOf(parsed);
  }

  private static String domain(String key) {
    if (key == null || key.length() > MAX_DOMAIN_LENGTH || !DOMAIN.matcher(key).matches()) {
      throw new IllegalStateException("Site list entry is not a lower-case domain");
    }
    return key;
  }

  private static <T> T readJson(byte[] file, TypeReference<T> type) {
    try {
      return new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(file, type);
    } catch (IOException unreadable) {
      throw new IllegalStateException("Site list could not be read", unreadable);
    }
  }

  private static byte[] checked(ClassLoader resources, Properties record, String file) {
    byte[] bytes = read(resources, file);
    String expected = require(record, file + ".sha256");
    String actual;
    try {
      actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException("SHA-256 unavailable", unavailable);
    }
    if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
      actual.getBytes(StandardCharsets.US_ASCII))) {
      throw new IllegalStateException("Site list " + file + " does not match its recorded digest");
    }
    return bytes;
  }

  private static byte[] read(ClassLoader resources, String file) {
    try (InputStream in = resources.getResourceAsStream(DIRECTORY + file)) {
      if (in == null) {
        throw new IllegalStateException("Site list file is missing: " + file);
      }
      return in.readAllBytes();
    } catch (IOException unreadable) {
      throw new IllegalStateException("Site list file could not be read: " + file, unreadable);
    }
  }

  private static String require(Properties record, String key) {
    String value = record.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("Site rules record has no " + key);
    }
    return value.strip();
  }

  /**
   * One site's published rules. {@code text} is the upstream string as it is in the copy; {@code notes} lists what
   * the reader skipped.
   */
  public record Site(String domain, String text, PasswordRules rules, List<String> notes) {
    public Site {
      notes = List.copyOf(notes);
    }
  }
}
