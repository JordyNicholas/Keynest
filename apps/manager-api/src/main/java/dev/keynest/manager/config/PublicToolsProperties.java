package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Who may use the password tools that take or return a password: validate, generate, hash-password and
 * verify-password, and the demo seal and open (ADR-0033 §5, T10). The policy and health routes stay as they are.
 */
@ConfigurationProperties(prefix = "keynest.tools")
public class PublicToolsProperties {

  /** {@code KEYNEST_PUBLIC_TOOLS}. */
  public enum Access {
    /** Anyone, as before: the homepage tools work without an account. */
    ON,
    /** Only a signed-in owner; anyone else gets 401. */
    SIGNED_IN,
    /** No one; the routes answer 404. */
    OFF
  }

  private Access publicAccess = Access.ON;

  public Access getPublicAccess() {
    return publicAccess;
  }

  public void setPublicAccess(Access publicAccess) {
    this.publicAccess = publicAccess;
  }
}
