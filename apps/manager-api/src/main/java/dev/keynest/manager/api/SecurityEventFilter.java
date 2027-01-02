package dev.keynest.manager.api;

import dev.keynest.manager.agent.AgentCaller;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Wrap the limiter so rejected requests also produce a payload-free outcome. A signed-in request's event also names
 * the owner account that central authentication resolved (ADR-0027 §7); any other request, a failed sign-in included,
 * names none.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class SecurityEventFilter extends OncePerRequestFilter {

  private static final String UUID_PATH = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
  private static final Pattern ITEM = Pattern.compile(ApiPaths.VAULT_ITEMS + "/" + UUID_PATH);
  private static final Pattern REVEAL = Pattern.compile(ApiPaths.VAULT_ITEMS + "/" + UUID_PATH + "/reveal");
  private static final Pattern RECOVER = Pattern
    .compile(ApiPaths.VAULT_RECENTLY_DELETED + "/" + UUID_PATH + "/recover");
  private static final Pattern USE_RECOVERY_CODE = Pattern
    .compile(ApiPaths.VAULT_ITEMS + "/" + UUID_PATH + "/recovery-codes/use");
  private static final Pattern PASSKEY_RENAME = Pattern
    .compile(ApiPaths.ACCOUNT_PASSKEYS + "/" + UUID_PATH + "/rename");
  private static final Pattern PASSKEY_REMOVE = Pattern
    .compile(ApiPaths.ACCOUNT_PASSKEYS + "/" + UUID_PATH + "/remove");
  private static final Pattern AI_KEY_REMOVE = Pattern.compile(ApiPaths.ACCOUNT_AI_KEYS + "/[a-z0-9-]{1,32}/remove");
  private static final Pattern RUN_TOKEN_REVOKE = Pattern
    .compile(ApiPaths.ACCOUNT_RUN_TOKENS + "/" + UUID_PATH + "/revoke");
  /**
   * The owner account ID of a signed-in request: set by central authentication, by the browser session routes, and by a
   * sign-in once it has issued its session. A refused sign-in never sets it.
   */
  static final String ACTOR = SecurityEventLogger.ACTOR;
  /** Set by the code step when a recovery code finished the sign-in, so the event says so (ADR-0029). */
  static final String RECOVERY_CODE_USED = SecurityEventFilter.class.getName() + ".recoveryCodeUsed";
  /**
   * Set by a handler that knows more than the path: how a step was proven, or which way the Passkey required switch went
   * (ADR-0034 §7). Server-side state only, cleared before each request.
   */
  static final String ACTION = SecurityEventFilter.class.getName() + ".action";
  /**
   * Set by a handler whose step already wrote its own event row and log line (ADR-0043 §6), so a success isn't recorded a
   * second time. Any other outcome of the request still is.
   */
  static final String STORED = SecurityEventFilter.class.getName() + ".stored";
  /**
   * Matched as routing matches, on the decoded path, so no spelling of an address skips the event.
   */
  private static final Map<PathPattern, Action> AGENT_ROUTES = Map.of(route(ApiPaths.MCP), Action.AGENT_CALL,
    route(ApiPaths.AGENTS_TOKEN), Action.AGENT_CONNECT, route(ApiPaths.ACCOUNT_AGENTS_APPROVE), Action.AGENT_APPROVE,
    route(ApiPaths.AGENTS_REVOKE), Action.AGENT_END, route(ApiPaths.ACCOUNT_AGENT_DISCONNECT), Action.AGENT_END);
  /** ADR-0047 §8: a success of these wrote its own event with its step; what they refuse is recorded here. */
  private static final Map<PathPattern, Action> AGENT_RUN_ROUTES = Map.of(route(ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS),
    Action.PASSKEY_CHECK, route(ApiPaths.ACCOUNT_HELPERS_START), Action.AGENT_HELPER_START,
    route(ApiPaths.HELPER_SESSION), Action.AGENT_HELPER_START, route(ApiPaths.ACCOUNT_TASK_ALLOW),
    Action.AGENT_TASK_ALLOW, route(ApiPaths.ACCOUNT_ASKING_ALLOW), Action.AGENT_ASK_ALLOW,
    route(ApiPaths.ACCOUNT_RUN_APPROVE), Action.AGENT_RUN_APPROVE, route(ApiPaths.HELPER_RUN_PICK_UP),
    Action.AGENT_RUN_RELEASE);
  /** ADR-0044 §7: the connection an agent route found, and the tool of a call that is to be recorded. */
  static final String AGENT = SecurityEventFilter.class.getName() + ".agent";
  static final String AGENT_TOOL = SecurityEventFilter.class.getName() + ".agentTool";
  private final SecurityEventLogger events;

  public SecurityEventFilter(SecurityEventLogger events) {
    this.events = events;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    // Request attributes are server-side state; clearing first means only this request's authentication can set it.
    request.removeAttribute(ACTOR);
    request.removeAttribute(RECOVERY_CODE_USED);
    request.removeAttribute(ACTION);
    request.removeAttribute(STORED);
    request.removeAttribute(AGENT);
    request.removeAttribute(AGENT_TOOL);
    Action agentAction = matched(request, AGENT_ROUTES);
    Action runAction = agentAction != null ? null : matched(request, AGENT_RUN_ROUTES);
    Action action = agentAction != null
      ? agentAction
      : runAction != null ? runAction : action(request.getMethod(), request.getRequestURI());
    if (action == null) {
      chain.doFilter(request, response);
      return;
    }
    boolean completed = false;
    try {
      chain.doFilter(request, response);
      completed = true;
    } finally {
      // Current controllers are synchronous. Future async routes need completion-aware handling.
      if (!request.isAsyncStarted()) {
        try {
          UUID actor = request.getAttribute(ACTOR) instanceof UUID owner ? owner : null;
          if (action == Action.AUTH_SECOND_FACTOR && Boolean.TRUE.equals(request.getAttribute(RECOVERY_CODE_USED)))
            action = Action.AUTH_SECOND_FACTOR_RECOVERY_CODE;
          if (request.getAttribute(ACTION) instanceof Action refined)
            action = refined;
          String aiResult = request.getAttribute(SecurityEventLogger.AI_RESULT) instanceof String result
            ? result
            : null;
          Map<?, ?> aiCall = request.getAttribute(SecurityEventLogger.AI_CALL) instanceof Map<?, ?> call ? call : null;
          int status = completed ? response.getStatus() : 500;
          boolean stored = Boolean.TRUE.equals(request.getAttribute(STORED)) && status >= 200 && status < 300;
          // With agent runs off (404) nothing is an event.
          stored |= runAction != null && status == 404 && actor == null;
          if (agentAction != null)
            agentEvent(request, action, status, actor);
          else if (aiResult == null && aiCall == null && !stored)
            events.record(action, status, actor);
          else if (aiCall == null && !stored)
            events.record(action, status, actor, aiResult);
          else if (!stored)
            events.record(action, status, actor, aiResult, aiCall);
        } catch (RuntimeException ignored) {
          // Observability failure must not change authorization or mask the application result.
        } finally {
          request.removeAttribute(ACTOR);
          request.removeAttribute(RECOVERY_CODE_USED);
          request.removeAttribute(ACTION);
          request.removeAttribute(STORED);
          request.removeAttribute(AGENT);
          request.removeAttribute(AGENT_TOOL);
          request.removeAttribute(SecurityEventLogger.AI_RESULT);
          request.removeAttribute(SecurityEventLogger.AI_CALL);
        }
      }
    }
  }

  /**
   * ADR-0044 §7. A call is recorded only when its handler says so, once an hour for each connection and tool; one that was
   * refused before its connection was known goes to the log alone. With agent tools off (404) nothing is an event, and
   * neither is an ending that ended nothing.
   */
  private void agentEvent(HttpServletRequest request, Action action, int status, UUID actor) {
    AgentCaller agent = request.getAttribute(AGENT) instanceof AgentCaller caller ? caller : null;
    if (agent == null && (status == 404 || action == Action.AGENT_END && status < 300))
      return;
    if (action != Action.AGENT_CALL) {
      events.recordAgent(action, status, agent == null ? actor : agent.ownerId(),
        agent == null ? null : agent.connectionId(), null);
    } else if (agent == null) {
      events.logAgentCall(status);
    } else if (request.getAttribute(AGENT_TOOL) instanceof String tool) {
      events.recordAgent(action, status, agent.ownerId(), agent.connectionId(), tool);
    }
  }

  private static PathPattern route(String pattern) {
    return PathPatternParser.defaultInstance.parse(pattern);
  }

  private static Action matched(HttpServletRequest request, Map<PathPattern, Action> routes) {
    if (!"POST".equals(request.getMethod()))
      return null;
    PathContainer path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    return routes.entrySet().stream().filter(entry -> entry.getKey().matches(path)).map(Map.Entry::getValue).findFirst()
      .orElse(null);
  }

  private static Action action(String method, String path) {
    if ("POST".equals(method)) {
      if (ApiPaths.VAULT_RESTORE_PREVIEW.equals(path))
        return Action.VAULT_RESTORE_PREVIEW;
      if (ApiPaths.VAULT_RESTORE_APPLY.equals(path))
        return Action.VAULT_RESTORE_APPLY;
      if (ApiPaths.VAULT_BATCH_DELETE.equals(path))
        return Action.VAULT_BATCH_DELETE;
      if (ApiPaths.VAULT_RECENTLY_DELETED_DELETE.equals(path))
        return Action.VAULT_DELETE_PERMANENTLY;
      if (RECOVER.matcher(path).matches())
        return Action.VAULT_RECOVER;
      if (ApiPaths.VAULT_HEALTH.equals(path))
        return Action.VAULT_HEALTH_CHECK;
      if (ApiPaths.VAULT_BREACH_CHECK.equals(path))
        return Action.VAULT_BREACH_CHECK;
      if (ApiPaths.VAULT_EXPORT_PREVIEW.equals(path))
        return Action.VAULT_EXPORT_PREVIEW;
      if (ApiPaths.VAULT_EXPORT_DOWNLOAD.equals(path))
        return Action.VAULT_EXPORT_DOWNLOAD;
      if (ApiPaths.AI_EXPLAIN.equals(path))
        return Action.AI_POLICY_EXPLAIN;
      if (ApiPaths.AI_RULES_SUGGEST.equals(path))
        return Action.AI_RULES_SUGGEST;
      if (ApiPaths.AI_RULES_READ_ERROR.equals(path))
        return Action.AI_RULES_ERROR_READ;
      if (ApiPaths.AI_BREACH_READ.equals(path))
        return Action.AI_BREACH_READ;
      if (ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW.equals(path))
        return Action.ACCOUNT_POLICY_PREVIEW;
      if (ApiPaths.REGISTRATION_REQUEST.equals(path))
        return Action.REGISTRATION_REQUEST;
      if (ApiPaths.REGISTRATION_ACTIVATE.equals(path))
        return Action.REGISTRATION_ACTIVATE;
      if (ApiPaths.OWNER_VERIFICATION_REQUEST.equals(path))
        return Action.OWNER_VERIFICATION_REQUEST;
      if (ApiPaths.OWNER_VERIFICATION_CONFIRM.equals(path))
        return Action.OWNER_VERIFICATION_CONFIRM;
      if (ApiPaths.AUTH_REGISTER.equals(path))
        return Action.AUTH_REGISTER;
      if (ApiPaths.AUTH_BOOTSTRAP.equals(path))
        return Action.AUTH_BOOTSTRAP;
      if (ApiPaths.AUTH_LOGIN.equals(path))
        return Action.AUTH_LOGIN;
      if (ApiPaths.AUTH_LOGIN_SECOND_FACTOR.equals(path))
        return Action.AUTH_SECOND_FACTOR;
      if (ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP.equals(path))
        return Action.SECOND_FACTOR_SETUP;
      if (ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM.equals(path))
        return Action.SECOND_FACTOR_ENABLE;
      if (ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES.equals(path))
        return Action.SECOND_FACTOR_RECOVERY_CODES;
      if (ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE.equals(path))
        return Action.SECOND_FACTOR_DISABLE;
      if (ApiPaths.AUTH_PASSWORD_CHANGE.equals(path))
        return Action.AUTH_PASSWORD_CHANGE;
      if (ApiPaths.AUTH_LOGOUT_ALL.equals(path))
        return Action.AUTH_LOGOUT_ALL;
      if (ApiPaths.AUTH_LOGOUT.equals(path))
        return Action.AUTH_LOGOUT;
      if (ApiPaths.AUTH_ME.equals(path))
        return Action.AUTH_ME;
      if (ApiPaths.BROWSER_BOOTSTRAP.equals(path))
        return Action.BROWSER_BOOTSTRAP;
      if (ApiPaths.BROWSER_LOGIN.equals(path))
        return Action.BROWSER_LOGIN;
      if (ApiPaths.BROWSER_LOGIN_SECOND_FACTOR.equals(path))
        return Action.AUTH_SECOND_FACTOR;
      if (ApiPaths.BROWSER_LOGOUT.equals(path))
        return Action.BROWSER_LOGOUT;
      if (ApiPaths.BROWSER_CLEAR.equals(path))
        return Action.BROWSER_CLEAR;
      if (ApiPaths.BROWSER_LOGOUT_ALL.equals(path))
        return Action.BROWSER_LOGOUT_ALL;
      if (ApiPaths.BROWSER_PASSWORD.equals(path))
        return Action.BROWSER_PASSWORD;
      if (ApiPaths.BROWSER_UNLOCK.equals(path))
        return Action.BROWSER_UNLOCK;
      if (ApiPaths.BROWSER_PASSKEY_CHECK.equals(path))
        return Action.PASSKEY_CHECK;
      if (ApiPaths.RUN_SECRETS.equals(path))
        return Action.RUN_TOKEN_USE;
      if (ApiPaths.ACCOUNT_RUN_TOKENS.equals(path))
        return Action.RUN_TOKEN_CREATE;
      if (RUN_TOKEN_REVOKE.matcher(path).matches())
        return Action.RUN_TOKEN_REVOKE;
      if (ApiPaths.ACCOUNT_PASSKEYS_OPTIONS.equals(path))
        return Action.PASSKEY_OPTIONS;
      if (ApiPaths.ACCOUNT_PASSKEYS.equals(path))
        return Action.PASSKEY_ADD;
      // The controller names the direction once the body is read; a request refused before that stays neutral.
      if (ApiPaths.ACCOUNT_PASSKEYS_REQUIRED.equals(path))
        return Action.PASSKEY_REQUIRED;
      if (PASSKEY_REMOVE.matcher(path).matches())
        return Action.PASSKEY_REMOVE;
      if (PASSKEY_RENAME.matcher(path).matches())
        return Action.PASSKEY_RENAME;
      if (ApiPaths.ACCOUNT_AI_KEYS.equals(path))
        return Action.AI_KEY_SAVE;
      if (ApiPaths.ACCOUNT_AI_KEYS_CONFIRM.equals(path))
        return Action.AI_KEY_CONFIRM;
      if (AI_KEY_REMOVE.matcher(path).matches())
        return Action.AI_KEY_REMOVE;
      if (ApiPaths.VAULT_ITEMS.equals(path))
        return Action.VAULT_CREATE;
      if (REVEAL.matcher(path).matches())
        return Action.VAULT_REVEAL;
      // ADR-0031 §5: marking a recovery code used reseals the item, so it is recorded as an update.
      if (USE_RECOVERY_CODE.matcher(path).matches())
        return Action.VAULT_UPDATE;
    }
    if (ApiPaths.VAULT_ITEMS.equals(path) && "GET".equals(method))
      return Action.VAULT_LIST;
    if (ApiPaths.VAULT_RECENTLY_DELETED.equals(path) && "GET".equals(method))
      return Action.VAULT_RECENTLY_DELETED_LIST;
    if (ITEM.matcher(path).matches()) {
      return switch (method) {
        case "GET" -> Action.VAULT_READ;
        case "PUT" -> Action.VAULT_UPDATE;
        case "DELETE" -> Action.VAULT_DELETE;
        default -> null;
      };
    }
    return null;
  }
}
