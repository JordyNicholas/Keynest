package dev.keynest.manager.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * The owner that central authentication resolved for this request (#413 slice 3). Set only by the central
 * authentication filter after a fresh bearer or CSRF-checked browser-cookie resolution, and cleared when the request
 * leaves it. Controllers that accept more than one transport read the owner from here instead of re-parsing the
 * Authorization header. Request attributes are server-side state, never client input.
 */
public final class RequestOwner {
  public static final String ATTRIBUTE = RequestOwner.class.getName() + ".owner";
  static final String TRANSPORT = RequestOwner.class.getName() + ".transport";

  private RequestOwner() {
  }

  public static void set(HttpServletRequest request, UserAccount account, SessionTransport transport) {
    request.setAttribute(ATTRIBUTE, account);
    request.setAttribute(TRANSPORT, transport);
  }

  public static void clear(HttpServletRequest request) {
    request.removeAttribute(ATTRIBUTE);
    request.removeAttribute(TRANSPORT);
  }

  /** The transport that proved the owner, or {@code null} when none was resolved for this request. */
  public static SessionTransport transport(HttpServletRequest request) {
    return request.getAttribute(ATTRIBUTE) instanceof UserAccount
      && request.getAttribute(TRANSPORT) instanceof SessionTransport transport ? transport : null;
  }

  /** The resolved owner on an optional-owner route, or {@code null} when the request is anonymous. */
  public static UserAccount optional(HttpServletRequest request) {
    return request.getAttribute(ATTRIBUTE) instanceof UserAccount account
      && request.getAttribute(TRANSPORT) instanceof SessionTransport ? account : null;
  }

  /** The resolved owner; 401 when central authentication did not resolve one for this request. */
  public static UserAccount require(HttpServletRequest request) {
    if (request.getAttribute(ATTRIBUTE) instanceof UserAccount account
      && request.getAttribute(TRANSPORT) instanceof SessionTransport)
      return account;
    throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "authentication required");
  }
}
