package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.ai.AiBreachNoticeController;
import dev.keynest.manager.ai.AiExplanationController;
import dev.keynest.manager.ai.AiRulesErrorController;
import dev.keynest.manager.ai.AiRulesSuggestionController;
import dev.keynest.manager.auth.AuthController;
import dev.keynest.manager.auth.BootstrapController;
import dev.keynest.manager.policy.AccountPasswordPolicyController;
import dev.keynest.manager.policy.ItemRulesCorrectionController;
import dev.keynest.manager.policy.SiteRulesController;
import dev.keynest.manager.tools.ToolsController;
import dev.keynest.manager.vault.VaultBreachController;
import dev.keynest.manager.vault.VaultController;
import dev.keynest.manager.vault.VaultHealthController;
import dev.keynest.manager.vault.PolicyImpactController;
import dev.keynest.manager.vault.VaultQueryController;
import dev.keynest.manager.vault.VaultRecentlyDeletedController;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPatternParser;

/** Explicit HTTP/handler decisions; a new application mapping has no implicit grant. */
@Component
public class RouteAccessCatalog {
  public enum Access {
    PUBLIC, OPTIONAL_BEARER, AUTHENTICATED,
    /** ADR-0043 §4: a run token and nothing else; never a session, a cookie or a browser page. */
    RUN_TOKEN,
    /** ADR-0044: a connected agent's token and nothing else, proven by {@link AgentGateFilter}. */
    AGENT,
    /** ADR-0047 §6: a helper's session and nothing else, let in by {@link HelperGateFilter}. */
    HELPER
  }
  public record Route(String method, String pattern, Class<?> controller, String handler, Access access) {
    public Route {
      // An overloaded handler name must be reviewed explicitly, never collapsed into one grant.
      long matches = java.util.Arrays.stream(controller.getDeclaredMethods())
        .filter(candidate -> candidate.getName().equals(handler)).count();
      if (matches != 1 || access == null)
        throw new IllegalStateException("Ambiguous route access binding");
    }
    public boolean matches(String verb, String path, HandlerMethod target) {
      return method.equals(verb) && pattern.equals(path)
        && controller.equals(ClassUtils.getUserClass(target.getBeanType()))
        && handler.equals(target.getMethod().getName());
    }
  }

  private static final List<Route> ROUTES = List.of(
    new Route("POST", ApiPaths.AUTH_REGISTER, AuthController.class, "register", Access.PUBLIC),
    new Route("GET", ApiPaths.AUTH_BOOTSTRAP, BootstrapController.class, "status", Access.PUBLIC),
    new Route("POST", ApiPaths.AUTH_BOOTSTRAP, BootstrapController.class, "create", Access.PUBLIC),
    new Route("POST", ApiPaths.REGISTRATION_REQUEST, VerificationController.class, "requestSignup", Access.PUBLIC),
    new Route("POST", ApiPaths.REGISTRATION_ACTIVATE, VerificationController.class, "activate", Access.PUBLIC),
    new Route("POST", ApiPaths.OWNER_VERIFICATION_REQUEST, VerificationController.class, "requestOwner",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.OWNER_VERIFICATION_CONFIRM, VerificationController.class, "confirmOwner",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AUTH_LOGIN, AuthController.class, "login", Access.PUBLIC),
    // Logout remains idempotent without a usable session; its controller revokes any presented digest.
    new Route("POST", ApiPaths.AUTH_LOGOUT, AuthController.class, "logout", Access.PUBLIC),
    new Route("POST", ApiPaths.AUTH_LOGOUT_ALL, SessionRevocationController.class, "revoke", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AUTH_PASSWORD_CHANGE, PasswordChangeController.class, "change", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AUTH_ME, AuthController.class, "me", Access.AUTHENTICATED),
    new Route("GET", ApiPaths.TOOLS_HEALTH, ToolsController.class, "health", Access.PUBLIC),
    new Route("GET", ApiPaths.TOOLS_POLICY, ToolsController.class, "policy", Access.OPTIONAL_BEARER),
    new Route("POST", ApiPaths.TOOLS_VALIDATE, ToolsController.class, "validate", Access.OPTIONAL_BEARER),
    new Route("POST", ApiPaths.TOOLS_GENERATE, ToolsController.class, "generate", Access.OPTIONAL_BEARER),
    // Subject to the development-demo gate in ToolsController; an optional owner for KEYNEST_PUBLIC_TOOLS=signed-in (T10).
    new Route("POST", ApiPaths.TOOLS_SEAL, ToolsController.class, "seal", Access.OPTIONAL_BEARER),
    new Route("POST", ApiPaths.TOOLS_OPEN, ToolsController.class, "open", Access.OPTIONAL_BEARER),
    // ADR-0033 T10: optional owner, so KEYNEST_PUBLIC_TOOLS=signed-in can keep them for signed-in owners.
    new Route("POST", ApiPaths.TOOLS_HASH_PASSWORD, ToolsController.class, "hashPassword", Access.OPTIONAL_BEARER),
    new Route("POST", ApiPaths.TOOLS_VERIFY_PASSWORD, ToolsController.class, "verifyPassword", Access.OPTIONAL_BEARER),
    new Route("GET", ApiPaths.VAULT_ITEMS, VaultController.class, "list", Access.AUTHENTICATED),
    new Route("GET", ApiPaths.VAULT_ITEMS + "/{id}", VaultController.class, "get", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_ITEMS, VaultController.class, "create", Access.AUTHENTICATED),
    new Route("PUT", ApiPaths.VAULT_ITEMS + "/{id}", VaultController.class, "update", Access.AUTHENTICATED),
    new Route("DELETE", ApiPaths.VAULT_ITEMS + "/{id}", VaultController.class, "delete", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_ITEMS + "/{id}/reveal", VaultController.class, "reveal", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_ITEMS + "/{id}/recovery-codes/use", VaultController.class, "useRecoveryCode",
      Access.AUTHENTICATED),
    new Route("GET", ApiPaths.VAULT_OVERVIEW, VaultQueryController.class, "overview", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_SEARCH, VaultQueryController.class, "search", Access.AUTHENTICATED),
    new Route("GET", ApiPaths.ACCOUNT_PASSWORD_POLICY, AccountPasswordPolicyController.class, "read",
      Access.AUTHENTICATED),
    new Route("PUT", ApiPaths.ACCOUNT_PASSWORD_POLICY, AccountPasswordPolicyController.class, "update",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSWORD_POLICY_CONVERT, AccountPasswordPolicyController.class, "convert",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_EXPORT_PREVIEW, VaultExportController.class, "preview", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_EXPORT_DOWNLOAD, VaultExportController.class, "download", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_RESTORE_PREVIEW, VaultRestoreController.class, "preview", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_RESTORE_APPLY, VaultRestoreController.class, "apply", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_BATCH_DELETE, VaultBatchDeleteController.class, "delete", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_RECENTLY_DELETED_DELETE, VaultBatchDeleteController.class, "deletePermanently",
      Access.AUTHENTICATED),
    new Route("GET", ApiPaths.VAULT_RECENTLY_DELETED, VaultRecentlyDeletedController.class, "list",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_RECENTLY_DELETED + "/{id}/recover", VaultRecentlyDeletedController.class,
      "recover", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_HEALTH, VaultHealthController.class, "check", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_SITE_RULES, SiteRulesController.class, "lookup", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_ITEM_RULES_CORRECT, ItemRulesCorrectionController.class, "correct",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AI_EXPLAIN, AiExplanationController.class, "explain", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AI_RULES_SUGGEST, AiRulesSuggestionController.class, "suggest", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AI_RULES_READ_ERROR, AiRulesErrorController.class, "read", Access.AUTHENTICATED),
    // ADR-0045: a pasted breach notice, and the saved items a breach affects.
    new Route("POST", ApiPaths.AI_BREACH_CLEAN, AiBreachNoticeController.class, "clean", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.AI_BREACH_READ, AiBreachNoticeController.class, "read", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.VAULT_BREACH_CHECK, VaultBreachController.class, "check", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW, PolicyImpactController.class, "preview",
      Access.AUTHENTICATED),
    // ADR-0029: the code step proves itself with its challenge; the account routes need a signed-in owner.
    new Route("POST", ApiPaths.AUTH_LOGIN_SECOND_FACTOR, SecondFactorController.class, "signIn", Access.PUBLIC),
    new Route("GET", ApiPaths.ACCOUNT_SECOND_FACTOR, SecondFactorController.class, "status", Access.AUTHENTICATED),
    // ADR-0033 §2: the owner's own recent security events.
    new Route("GET", ApiPaths.ACCOUNT_ACTIVITY, AccountActivityController.class, "activity", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP, SecondFactorController.class, "setup",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, SecondFactorController.class, "confirm",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES, SecondFactorController.class, "recoveryCodes",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE, SecondFactorController.class, "disable",
      Access.AUTHENTICATED),
    // ADR-0034 §5: passkeys, browser sessions only (the controller refuses a bearer session).
    new Route("GET", ApiPaths.ACCOUNT_PASSKEYS, PasskeyController.class, "list", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSKEYS_OPTIONS, PasskeyController.class, "options", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSKEYS, PasskeyController.class, "add", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSKEY_RENAME, PasskeyController.class, "rename", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSKEY_REMOVE, PasskeyController.class, "remove", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_PASSKEYS_REQUIRED, PasskeyController.class, "required", Access.AUTHENTICATED),
    // ADR-0041 §5: saved AI provider keys; the controller refuses a bearer session where a browser session is needed.
    new Route("GET", ApiPaths.ACCOUNT_AI_KEYS, SavedAiKeyController.class, "list", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AI_KEYS, SavedAiKeyController.class, "save", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, SavedAiKeyController.class, "confirm", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AI_KEY_REMOVE, SavedAiKeyController.class, "remove", Access.AUTHENTICATED),
    // ADR-0043: the owner's run tokens (the controller refuses a bearer session for making one), and the one route that
    // takes a run token.
    new Route("GET", ApiPaths.ACCOUNT_RUN_TOKENS, RunTokenController.class, "list", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_RUN_TOKENS, RunTokenController.class, "create", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_RUN_TOKEN_REVOKE, RunTokenController.class, "revoke", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.RUN_SECRETS, RunSecretsController.class, "secrets", Access.RUN_TOKEN),
    // ADR-0044 §2: connected AI agents. AgentGateFilter answers 404 on all of these while agent tools are off.
    new Route("POST", ApiPaths.MCP, AgentMcpController.class, "answer", Access.AGENT),
    new Route("GET", ApiPaths.MCP_METADATA, AgentOAuthController.class, "resource", Access.PUBLIC),
    new Route("GET", ApiPaths.AGENT_ISSUER_METADATA, AgentOAuthController.class, "issuer", Access.PUBLIC),
    new Route("POST", ApiPaths.AGENTS_TOKEN, AgentOAuthController.class, "exchange", Access.PUBLIC),
    new Route("POST", ApiPaths.AGENTS_REVOKE, AgentOAuthController.class, "revoke", Access.PUBLIC),
    new Route("GET", ApiPaths.ACCOUNT_AGENTS, AgentAccountController.class, "list", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENTS_CHECK, AgentAccountController.class, "check", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENTS_APPROVE, AgentAccountController.class, "approve", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENT_DISCONNECT, AgentAccountController.class, "disconnect",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENTS_ADDED, AgentAccountController.class, "add", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENT_ADDED_REMOVE, AgentAccountController.class, "remove",
      Access.AUTHENTICATED),
    // ADR-0047: agent runs. HelperGateFilter answers 404 on all of these while agent runs are off. A start
    // code proves itself; the other helper routes take a helper's session and nothing else.
    new Route("GET", ApiPaths.ACCOUNT_AGENT_RUNS, AgentRunController.class, "list", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS, AgentRunController.class, "options", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_HELPERS_START, AgentRunController.class, "start", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_HELPER_REMOVE, AgentRunController.class, "remove", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_TASK_ALLOW, AgentRunController.class, "allowTask", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_TASK_DISALLOW, AgentRunController.class, "disallowTask", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_ASKING_ALLOW, AgentRunController.class, "allowAsking", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_ASKING_DISALLOW, AgentRunController.class, "disallowAsking",
      Access.AUTHENTICATED),
    new Route("POST", ApiPaths.HELPER_SESSION, HelperController.class, "session", Access.PUBLIC),
    new Route("POST", ApiPaths.HELPER_TASKS, HelperController.class, "tasks", Access.HELPER),
    new Route("GET", ApiPaths.ACCOUNT_RUNS, AgentRunController.class, "runs", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_RUN_APPROVE, AgentRunController.class, "approve", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.ACCOUNT_RUN_DECLINE, AgentRunController.class, "decline", Access.AUTHENTICATED),
    new Route("POST", ApiPaths.HELPER_END, HelperController.class, "end", Access.HELPER),
    new Route("POST", ApiPaths.HELPER_WORK, HelperController.class, "work", Access.HELPER),
    new Route("POST", ApiPaths.HELPER_RUN_FILES, HelperController.class, "files", Access.HELPER),
    new Route("POST", ApiPaths.HELPER_RUN_PICK_UP, HelperController.class, "pickUp", Access.HELPER),
    new Route("POST", ApiPaths.HELPER_RUN_END, HelperController.class, "ended", Access.HELPER));
  private static final Map<Route, org.springframework.web.util.pattern.PathPattern> PATTERNS = ROUTES.stream()
    .collect(Collectors.toUnmodifiableMap(Function.identity(),
      route -> PathPatternParser.defaultInstance.parse(route.pattern())));

  public List<Route> routes() {
    return ROUTES;
  }

  /**
   * Routes whose owner may be proven by a CSRF-checked browser cookie when browser sessions are enabled: Vault reads and
   * reveal (#413 slice 3), Vault item writes and the optional-owner policy tools (slice 6), export and restore (slice 7), the account password policy and AI explanations (slice 8a), policy conversion and site rules (ADR-0030), owner email verification (slice 8b), the Vault health report (ADR-0028), and the second-factor account routes (ADR-0029). Every other authenticated route keeps bearer-only authority,
   * so a lone cookie there is no credential (401).
   */
  private static final Set<String> COOKIE_AUTHORITY = Set.of("GET " + ApiPaths.VAULT_ITEMS,
    "GET " + ApiPaths.VAULT_ITEMS + "/{id}", "POST " + ApiPaths.VAULT_ITEMS + "/{id}/reveal",
    "GET " + ApiPaths.VAULT_OVERVIEW, "POST " + ApiPaths.VAULT_SEARCH, "POST " + ApiPaths.VAULT_ITEMS,
    "PUT " + ApiPaths.VAULT_ITEMS + "/{id}", "DELETE " + ApiPaths.VAULT_ITEMS + "/{id}",
    // Marking a recovery code used (ADR-0031 §5) is a Vault item write like the PUT above.
    "POST " + ApiPaths.VAULT_ITEMS + "/{id}/recovery-codes/use",
    // Optional-owner tools: with a CSRF header the cookie selects the account policy; without one they stay anonymous.
    "GET " + ApiPaths.TOOLS_POLICY, "POST " + ApiPaths.TOOLS_VALIDATE, "POST " + ApiPaths.TOOLS_GENERATE,
    "POST " + ApiPaths.TOOLS_HASH_PASSWORD, "POST " + ApiPaths.TOOLS_VERIFY_PASSWORD,
    // Export and restore (slice 7) use the typed browser paths with fresh per-step session and credential checks.
    "POST " + ApiPaths.VAULT_EXPORT_PREVIEW, "POST " + ApiPaths.VAULT_EXPORT_DOWNLOAD,
    "POST " + ApiPaths.VAULT_RESTORE_PREVIEW, "POST " + ApiPaths.VAULT_RESTORE_APPLY,
    // Batch delete (#468) re-checks the account password and this exact session inside the deleting transaction.
    "POST " + ApiPaths.VAULT_BATCH_DELETE,
    // ADR-0036 §3: deleting permanently takes the same password and session checks as batch delete; the list and
    // recovering are plain owner routes.
    "POST " + ApiPaths.VAULT_RECENTLY_DELETED_DELETE, "GET " + ApiPaths.VAULT_RECENTLY_DELETED,
    "POST " + ApiPaths.VAULT_RECENTLY_DELETED + "/{id}/recover",
    // The Vault health report (ADR-0028) opens items in memory and returns no secret; same per-use checks.
    "POST " + ApiPaths.VAULT_HEALTH,
    // Account password policy and AI explanations (slice 8a): plain owner routes, same per-use checks.
    "GET " + ApiPaths.ACCOUNT_PASSWORD_POLICY, "PUT " + ApiPaths.ACCOUNT_PASSWORD_POLICY, "POST " + ApiPaths.AI_EXPLAIN,
    // Policy conversion (ADR-0030 §7) reads the account's rules and stores nothing.
    "POST " + ApiPaths.ACCOUNT_PASSWORD_POLICY_CONVERT,
    // ADR-0039: the impact preview (counts only, charged to the reveal budget) and rules suggested from pasted text.
    "POST " + ApiPaths.ACCOUNT_PASSWORD_POLICY_PREVIEW, "POST " + ApiPaths.AI_RULES_SUGGEST,
    // ADR-0045: reading a pasted breach notice, and the breach check, which opens items in memory like the report.
    "POST " + ApiPaths.AI_BREACH_CLEAN, "POST " + ApiPaths.AI_BREACH_READ, "POST " + ApiPaths.VAULT_BREACH_CHECK,
    // Site rules for an item URL (ADR-0030 §7) read the pinned site list and the account's rules; they store nothing.
    "POST " + ApiPaths.VAULT_SITE_RULES,
    // ADR-0046 §3: corrects rules that the body holds, with the account's rules; stores nothing.
    "POST " + ApiPaths.VAULT_ITEM_RULES_CORRECT,
    // ADR-0046 §4: reads a website's pasted error with the owner's provider; stores nothing.
    "POST " + ApiPaths.AI_RULES_READ_ERROR,
    // Owner email verification (slice 8b) uses the typed browser path bound to the initiating session.
    "POST " + ApiPaths.OWNER_VERIFICATION_REQUEST, "POST " + ApiPaths.OWNER_VERIFICATION_CONFIRM,
    // The second factor (ADR-0029): password re-checks and an in-transaction check of this exact session.
    "GET " + ApiPaths.ACCOUNT_SECOND_FACTOR, "POST " + ApiPaths.ACCOUNT_SECOND_FACTOR_SETUP,
    "POST " + ApiPaths.ACCOUNT_SECOND_FACTOR_CONFIRM, "POST " + ApiPaths.ACCOUNT_SECOND_FACTOR_RECOVERY_CODES,
    "POST " + ApiPaths.ACCOUNT_SECOND_FACTOR_DISABLE,
    // The owner's own recent security events (ADR-0033 §2): a read of fixed fields.
    "GET " + ApiPaths.ACCOUNT_ACTIVITY,
    // Passkeys (ADR-0034 §5): browser sessions only; password re-checks and an in-transaction check of this session.
    "GET " + ApiPaths.ACCOUNT_PASSKEYS, "POST " + ApiPaths.ACCOUNT_PASSKEYS_OPTIONS,
    "POST " + ApiPaths.ACCOUNT_PASSKEYS, "POST " + ApiPaths.ACCOUNT_PASSKEY_RENAME,
    "POST " + ApiPaths.ACCOUNT_PASSKEY_REMOVE, "POST " + ApiPaths.ACCOUNT_PASSKEYS_REQUIRED,
    // Saved AI provider keys (ADR-0041 §5): no route returns a key; confirming replaces this exact session.
    "GET " + ApiPaths.ACCOUNT_AI_KEYS, "POST " + ApiPaths.ACCOUNT_AI_KEYS, "POST " + ApiPaths.ACCOUNT_AI_KEYS_CONFIRM,
    "POST " + ApiPaths.ACCOUNT_AI_KEY_REMOVE,
    // Run tokens (ADR-0043 §5): making one proves the password again and checks this exact session in its transaction.
    "GET " + ApiPaths.ACCOUNT_RUN_TOKENS, "POST " + ApiPaths.ACCOUNT_RUN_TOKENS,
    "POST " + ApiPaths.ACCOUNT_RUN_TOKEN_REVOKE,
    // Connected AI agents (ADR-0044 §2): approving takes fresh proof; no route returns a token to a browser.
    "GET " + ApiPaths.ACCOUNT_AGENTS, "POST " + ApiPaths.ACCOUNT_AGENTS_CHECK,
    "POST " + ApiPaths.ACCOUNT_AGENTS_APPROVE, "POST " + ApiPaths.ACCOUNT_AGENT_DISCONNECT,
    "POST " + ApiPaths.ACCOUNT_AGENTS_ADDED, "POST " + ApiPaths.ACCOUNT_AGENT_ADDED_REMOVE,
    // Agent runs (ADR-0047 §4): each step that gives access takes a passkey made for exactly that step.
    "GET " + ApiPaths.ACCOUNT_AGENT_RUNS, "POST " + ApiPaths.ACCOUNT_AGENT_RUNS_OPTIONS,
    "POST " + ApiPaths.ACCOUNT_HELPERS_START, "POST " + ApiPaths.ACCOUNT_HELPER_REMOVE,
    "POST " + ApiPaths.ACCOUNT_TASK_ALLOW, "POST " + ApiPaths.ACCOUNT_TASK_DISALLOW,
    "POST " + ApiPaths.ACCOUNT_ASKING_ALLOW, "POST " + ApiPaths.ACCOUNT_ASKING_DISALLOW, "GET " + ApiPaths.ACCOUNT_RUNS,
    "POST " + ApiPaths.ACCOUNT_RUN_APPROVE, "POST " + ApiPaths.ACCOUNT_RUN_DECLINE);

  /**
   * Filter-side check before routing: eligible only when every catalog route this request could match is eligible, so
   * a later literal route that a pattern such as {@code /{id}} also matches can never inherit cookie authority.
   */
  public boolean cookieAuthority(String method, PathContainer path) {
    String verb = "HEAD".equals(method) ? "GET" : method;
    var matching = ROUTES.stream().filter(route -> route.method().equals(verb) && PATTERNS.get(route).matches(path))
      .toList();
    return !matching.isEmpty() && matching.stream().allMatch(this::cookieAuthority);
  }

  /** Handler-side check on the exact route Spring resolved. */
  public boolean cookieAuthority(Route route) {
    return route != null && COOKIE_AUTHORITY.contains(route.method() + " " + route.pattern());
  }

  public Access pathAccess(String method, PathContainer path) {
    String verb = "HEAD".equals(method) ? "GET" : method;
    return ROUTES.stream().filter(route -> route.method().equals(verb) && PATTERNS.get(route).matches(path))
      .map(Route::access).findFirst().orElse(Access.AUTHENTICATED);
  }

  public Route resolve(String method, String pattern, HandlerMethod handler) {
    // Spring supports HEAD via the matching GET handler; no new content permission is granted.
    String verb = "HEAD".equals(method) ? "GET" : method;
    return ROUTES.stream().filter(route -> route.matches(verb, pattern, handler)).findFirst().orElse(null);
  }
}
