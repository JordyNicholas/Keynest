package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.config.BrowserSessionProperties;
import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Where passkeys work (ADR-0034 §2): only with browser sessions on and {@code KEYNEST_BROWSER_ORIGIN} set. The relying
 * party is Manager Web's address: the RP ID is the origin's host, or a parent domain of it named by
 * {@code KEYNEST_PASSKEY_RP_ID}, and the only accepted origin is that origin exactly. An IP address is never an RP ID;
 * such an installation has passkeys off. An invalid {@code KEYNEST_PASSKEY_RP_ID} stops the start.
 */
@Component
public final class PasskeySettings {
  private static final Logger LOG = LoggerFactory.getLogger(PasskeySettings.class);
  private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
  private static final Pattern IPV4 = Pattern.compile("[0-9]+(\\.[0-9]+){3}");

  private final boolean enabled;
  private final String origin;
  private final String rpId;

  PasskeySettings(BrowserSessionProperties browser, @Value("${keynest.passkey.rp-id:}") String rpIdSetting) {
    String configured = rpIdSetting == null ? "" : rpIdSetting.trim();
    String host = browser.isEnabled() ? host(browser.getOrigin()) : null;
    if (host == null) {
      enabled = false;
      origin = null;
      rpId = null;
      if (!configured.isEmpty())
        LOG.warn("KEYNEST_PASSKEY_RP_ID is set but passkeys are off: they need browser sessions and "
          + "KEYNEST_BROWSER_ORIGIN.");
      return;
    }
    if (ipAddress(host)) {
      enabled = false;
      origin = null;
      rpId = null;
      LOG.warn("Passkeys are off: KEYNEST_BROWSER_ORIGIN names an IP address, which cannot be a passkey RP ID.");
      if (!configured.isEmpty())
        throw new IllegalStateException("KEYNEST_PASSKEY_RP_ID cannot be used with an IP address origin");
      return;
    }
    if (!configured.isEmpty() && !parentOrSelf(host, configured))
      throw new IllegalStateException("KEYNEST_PASSKEY_RP_ID must be the host of KEYNEST_BROWSER_ORIGIN or a parent "
        + "domain of it with at least two labels, in lower case");
    enabled = true;
    origin = browser.getOrigin();
    rpId = configured.isEmpty() ? host : configured;
  }

  /** Whether passkeys work on this installation. When off, every passkey route answers 404 and no switch is enforced. */
  public boolean enabled() {
    return enabled;
  }

  /** Manager Web's exact origin; the only one a passkey response may name. */
  public String origin() {
    requireEnabled();
    return origin;
  }

  public String rpId() {
    requireEnabled();
    return rpId;
  }

  private void requireEnabled() {
    if (!enabled)
      throw new IllegalStateException("Passkeys are off");
  }

  /** The host of a canonical HTTPS origin, or {@code null} when there is none to use. */
  private static String host(String origin) {
    if (origin == null || origin.isBlank())
      return null;
    try {
      URI uri = URI.create(origin);
      if (!"https".equals(uri.getScheme()) || uri.getHost() == null)
        return null;
      return uri.getHost();
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  static boolean ipAddress(String host) {
    return host.startsWith("[") || host.contains(":") || IPV4.matcher(host).matches();
  }

  /**
   * The setting must be the host or a parent domain of it, with at least two labels, so a top-level domain is never an
   * RP ID. Browsers also refuse a public suffix (such as {@code co.uk}) as an RP ID, so a passkey is never made there.
   */
  static boolean parentOrSelf(String host, String candidate) {
    if (!candidate.equals(candidate.toLowerCase(Locale.ROOT)) || candidate.endsWith(".") || ipAddress(candidate))
      return false;
    String[] labels = candidate.split("\\.", -1);
    if (labels.length < 2)
      return false;
    for (String label : labels)
      if (!LABEL.matcher(label).matches())
        return false;
    return host.equals(candidate) || host.endsWith("." + candidate);
  }
}
