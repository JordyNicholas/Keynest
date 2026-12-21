package dev.keynest.manager.api;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.PasswordChangeService;
import dev.keynest.manager.auth.SessionRevocationService;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.BrowserSignInService;
import dev.keynest.manager.auth.BrowserUnlockService;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.secondfactor.PasskeyService;
import dev.keynest.manager.auth.SecondFactorSignIn;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.http.ClientIpResolver;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the browser cookie lifecycle routes only when the operator's configuration enables them (#413): the flag
 * {@code true}, or its {@code auto} default with an origin set (D20, resolved before this condition by
 * {@link dev.keynest.manager.config.BrowserSessionModeResolver}). With the flag off none of these beans exist and
 * {@code /api/v1/browser/**} stays an unknown, default-denied route.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "keynest.browser-session", name = "enabled", havingValue = "true")
public class BrowserSessionConfiguration {
  @Bean
  FilterRegistrationBean<BrowserLifecycleFilter> browserLifecycle(BrowserSessionProperties properties,
    BrowserCsrfState state, BrowserSignInService signIns, AuthenticatedSessionResolver sessions, AuthService accounts,
    ClientIpResolver clients, PasswordChangeService passwords, SessionRevocationService revocations,
    SecondFactorSignIn codeSteps, BrowserUnlockService unlocks, PasskeyService passkeys, OwnerSessionProof proof) {
    BrowserHttpAdmission admission;
    try {
      admission = new BrowserHttpAdmission(properties.getOrigin());
    } catch (IllegalArgumentException invalid) {
      throw new IllegalStateException("keynest.browser-session.origin must be one canonical HTTPS origin "
        + "(scheme and host only, lower case, no default port) when browser sessions are on "
        + "(keynest.browser-session.enabled=true, or auto with an origin set)");
    }
    var csrf = new BrowserCsrfComponents(state);
    var filter = new BrowserLifecycleFilter(admission, csrf,
      new BrowserSignInComponents(signIns, csrf, clients, codeSteps), sessions, accounts, clients, passwords,
      revocations, unlocks, passkeys, proof);
    var registration = new FilterRegistrationBean<>(filter);
    registration.setName("browserLifecycle");
    registration.addUrlPatterns(BrowserLifecycleFilter.PREFIX + "*");
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    // After headers (+10), security events (+20), CORS (+25), path filters (+30) and edge rate limits (+40); before
    // central bearer authentication (+50), which therefore never sees browser lifecycle requests.
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 45);
    return registration;
  }

  @Bean
  BrowserCookieAuthority browserCookieAuthority(BrowserSessionProperties properties, BrowserCsrfState state,
    AuthenticatedSessionResolver sessions, AuthService accounts) {
    // The origin is validated by browserLifecycle above, which refuses startup unless it is canonical HTTPS.
    return new BrowserCookieAuthority(properties.getOrigin(), new BrowserCsrfComponents(state), sessions, accounts);
  }

  @Bean
  FilterRegistrationBean<BrowserCredentialBoundaryFilter> browserCredentialBoundary() {
    var registration = new FilterRegistrationBean<>(new BrowserCredentialBoundaryFilter());
    registration.setName("browserCredentialBoundary");
    registration.addUrlPatterns("/*");
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    // Before central bearer authentication (+50) so an ambiguous request never reaches identity or a handler.
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 46);
    return registration;
  }
}
