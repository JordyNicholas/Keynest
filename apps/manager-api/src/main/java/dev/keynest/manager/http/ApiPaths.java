package dev.keynest.manager.http;

import java.util.Set;

/**
 * Shared HTTP path catalog for Manager API edge code (controllers, filters, tests).
 * Domain services stay path-agnostic — do not import this from use cases or libs.
 */
public final class ApiPaths {

  public static final String API_V1 = "/api/v1";
  public static final String API_PATTERN = "/api/**";

  public static final String TOOLS = API_V1 + "/tools";
  public static final String TOOLS_HEALTH = TOOLS + "/health";
  public static final String TOOLS_POLICY = TOOLS + "/policy";
  public static final String TOOLS_VALIDATE = TOOLS + "/validate";
  public static final String TOOLS_GENERATE = TOOLS + "/generate";
  public static final String TOOLS_SEAL = TOOLS + "/seal";
  public static final String TOOLS_OPEN = TOOLS + "/open";
  public static final String TOOLS_HASH_PASSWORD = TOOLS + "/hash-password";
  public static final String TOOLS_VERIFY_PASSWORD = TOOLS + "/verify-password";

  public static final String AUTH = API_V1 + "/auth";
  public static final String AUTH_REGISTER = AUTH + "/register";
  public static final String AUTH_BOOTSTRAP = AUTH + "/bootstrap";
  public static final String REGISTRATION_REQUEST = AUTH + "/registrations/request";
  public static final String REGISTRATION_ACTIVATE = AUTH + "/registrations/activate";
  public static final String OWNER_VERIFICATION_REQUEST = API_V1 + "/account/email-verification/request";
  public static final String OWNER_VERIFICATION_CONFIRM = API_V1 + "/account/email-verification/confirm";
  public static final String AUTH_LOGIN = AUTH + "/login";
  /** ADR-0029: the code step of a bearer sign-in whose account has a second factor. */
  public static final String AUTH_LOGIN_SECOND_FACTOR = AUTH_LOGIN + "/second-factor";
  /** Browser cookie lifecycle (#413); served only when browser sessions are enabled. */
  public static final String BROWSER = API_V1 + "/browser";
  public static final String BROWSER_BOOTSTRAP = BROWSER + "/bootstrap";
  public static final String BROWSER_LOGIN = BROWSER + "/login";
  public static final String BROWSER_LOGIN_SECOND_FACTOR = BROWSER_LOGIN + "/second-factor";
  public static final String BROWSER_LOGOUT = BROWSER + "/logout";
  public static final String BROWSER_CLEAR = BROWSER + "/clear";
  public static final String BROWSER_LOGOUT_ALL = BROWSER + "/logout-all";
  public static final String BROWSER_PASSWORD = BROWSER + "/password";
  /** ADR-0033 §2: prove the password again to reveal more passwords in this browser session. */
  public static final String BROWSER_UNLOCK = BROWSER + "/unlock";
  /** ADR-0034 §5: passkey request options for one later step of this browser session. */
  public static final String BROWSER_PASSKEY_CHECK = BROWSER + "/passkey-check";
  public static final String AUTH_LOGOUT = AUTH + "/logout";
  public static final String AUTH_LOGOUT_ALL = AUTH + "/logout-all";
  public static final String AUTH_PASSWORD_CHANGE = AUTH + "/password";
  public static final String AUTH_ME = AUTH + "/me";

  public static final String VAULT_ITEMS = API_V1 + "/vault/items";
  public static final String VAULT_SEARCH = VAULT_ITEMS + "/search";
  public static final String VAULT_BATCH_DELETE = VAULT_ITEMS + "/batch-delete";
  /** ADR-0036 §3: the owner's items in Recently deleted. */
  public static final String VAULT_RECENTLY_DELETED = API_V1 + "/vault/recently-deleted";
  public static final String VAULT_RECENTLY_DELETED_DELETE = VAULT_RECENTLY_DELETED + "/delete-permanently";
  public static final String VAULT_OVERVIEW = API_V1 + "/vault/overview";
  public static final String VAULT_HEALTH = API_V1 + "/vault/health";
  /** ADR-0045 §5: the saved items at a site or company that had a breach; the names go in the body. */
  public static final String VAULT_BREACH_CHECK = API_V1 + "/vault/breach-check";
  /** The rules and change-password link for an item URL (ADR-0030 §7); the URL goes in the body. */
  public static final String VAULT_SITE_RULES = API_V1 + "/vault/site-rules";
  /** ADR-0046 §3: an item's own rules, corrected from what a website said; the rules go in the body. */
  public static final String VAULT_ITEM_RULES_CORRECT = API_V1 + "/vault/item-rules/correct";
  public static final String VAULT_EXPORTS = API_V1 + "/vault/exports";
  public static final String VAULT_EXPORT_PREVIEW = VAULT_EXPORTS + "/preview";
  public static final String VAULT_EXPORT_DOWNLOAD = VAULT_EXPORTS + "/download";
  public static final String VAULT_RESTORES = API_V1 + "/vault/restores";
  public static final String VAULT_RESTORE_PREVIEW = VAULT_RESTORES + "/preview";
  public static final String VAULT_RESTORE_APPLY = VAULT_RESTORES + "/apply";
  public static final String AI_EXPLAIN = API_V1 + "/ai/policy/explain";
  /** ADR-0039 §2: Password Rules suggested from the owner's pasted rule text. */
  public static final String AI_RULES_SUGGEST = API_V1 + "/ai/rules/suggest";
  /** ADR-0046 §4: reads a website's pasted error with the owner's provider, to fill in the correction's form. */
  public static final String AI_RULES_READ_ERROR = API_V1 + "/ai/rules/read-error";
  /** ADR-0045 §3: takes private details out of a pasted breach notice; calls no provider. */
  public static final String AI_BREACH_CLEAN = API_V1 + "/ai/breach/clean";
  /** ADR-0045 §4: reads a cleaned breach notice with the owner's provider. */
  public static final String AI_BREACH_READ = API_V1 + "/ai/breach/read";
  public static final String ACCOUNT_PASSWORD_POLICY = API_V1 + "/account/password-policy";
  /** Converts between policy files, site rules strings and the account's rules (ADR-0030 §7). */
  public static final String ACCOUNT_PASSWORD_POLICY_CONVERT = ACCOUNT_PASSWORD_POLICY + "/convert";
  /** ADR-0039 §1: counts of the items a draft of the account rules would affect; saves nothing. */
  public static final String ACCOUNT_PASSWORD_POLICY_PREVIEW = ACCOUNT_PASSWORD_POLICY + "/preview";
  /** ADR-0029: the owner's authenticator-app second factor. */
  public static final String ACCOUNT_SECOND_FACTOR = API_V1 + "/account/second-factor";
  /** ADR-0033 §2: the owner's own recent security events. */
  public static final String ACCOUNT_ACTIVITY = API_V1 + "/account/activity";
  public static final String ACCOUNT_SECOND_FACTOR_SETUP = ACCOUNT_SECOND_FACTOR + "/setup";
  public static final String ACCOUNT_SECOND_FACTOR_CONFIRM = ACCOUNT_SECOND_FACTOR + "/confirm";
  public static final String ACCOUNT_SECOND_FACTOR_RECOVERY_CODES = ACCOUNT_SECOND_FACTOR + "/recovery-codes";
  public static final String ACCOUNT_SECOND_FACTOR_DISABLE = ACCOUNT_SECOND_FACTOR + "/disable";
  /** ADR-0034 §5: passkeys, on browser sessions only. */
  public static final String ACCOUNT_PASSKEYS = API_V1 + "/account/passkeys";
  public static final String ACCOUNT_PASSKEYS_OPTIONS = ACCOUNT_PASSKEYS + "/options";
  public static final String ACCOUNT_PASSKEYS_REQUIRED = ACCOUNT_PASSKEYS + "/required";
  public static final String ACCOUNT_PASSKEY = ACCOUNT_PASSKEYS + "/{id}";
  public static final String ACCOUNT_PASSKEY_RENAME = ACCOUNT_PASSKEY + "/rename";
  public static final String ACCOUNT_PASSKEY_REMOVE = ACCOUNT_PASSKEY + "/remove";

  /** ADR-0041: the owner's saved AI provider keys; saving and confirming on browser sessions only. */
  public static final String ACCOUNT_AI_KEYS = API_V1 + "/account/ai-keys";
  public static final String ACCOUNT_AI_KEYS_CONFIRM = ACCOUNT_AI_KEYS + "/confirm";
  public static final String ACCOUNT_AI_KEY_REMOVE = ACCOUNT_AI_KEYS + "/{providerId}/remove";

  /** ADR-0043 §5: the owner's run tokens; making one on browser sessions only. */
  public static final String ACCOUNT_RUN_TOKENS = API_V1 + "/account/run-tokens";
  public static final String ACCOUNT_RUN_TOKEN_REVOKE = ACCOUNT_RUN_TOKENS + "/{id}/revoke";
  /** ADR-0043 §4: the one route a run token works on. */
  public static final String RUN_SECRETS = API_V1 + "/run/secrets";

  /** ADR-0044: read-only tools for connected AI agents, their two metadata documents, and the token exchange. */
  public static final String MCP = API_V1 + "/mcp";
  public static final String MCP_METADATA = MCP + "/metadata";
  /** Agents look for this one at the root of the site (RFC 8414), so the proxy must pass it to the API too. */
  public static final String AGENT_ISSUER_METADATA = "/.well-known/oauth-authorization-server";
  public static final String AGENTS = API_V1 + "/agents";
  public static final String AGENTS_TOKEN = AGENTS + "/token";
  public static final String AGENTS_REVOKE = AGENTS + "/revoke";
  /** The owner's connected agents; everything but listing and disconnecting on browser sessions only. */
  public static final String ACCOUNT_AGENTS = API_V1 + "/account/agents";
  public static final String ACCOUNT_AGENTS_CHECK = ACCOUNT_AGENTS + "/check";
  public static final String ACCOUNT_AGENTS_APPROVE = ACCOUNT_AGENTS + "/approve";
  public static final String ACCOUNT_AGENT_DISCONNECT = ACCOUNT_AGENTS + "/{id}/disconnect";
  public static final String ACCOUNT_AGENTS_ADDED = ACCOUNT_AGENTS + "/added";
  public static final String ACCOUNT_AGENT_ADDED_REMOVE = ACCOUNT_AGENTS_ADDED + "/{id}/remove";

  /** ADR-0047: the setup for agent runs; changes that give access take a browser session and a passkey. */
  public static final String ACCOUNT_AGENT_RUNS = API_V1 + "/account/agent-runs";
  public static final String ACCOUNT_AGENT_RUNS_OPTIONS = ACCOUNT_AGENT_RUNS + "/options";
  public static final String ACCOUNT_HELPERS_START = ACCOUNT_AGENT_RUNS + "/helpers/start";
  public static final String ACCOUNT_HELPER_REMOVE = ACCOUNT_AGENT_RUNS + "/helpers/{id}/remove";
  public static final String ACCOUNT_TASK_ALLOW = ACCOUNT_AGENT_RUNS + "/tasks/{id}/allow";
  public static final String ACCOUNT_TASK_DISALLOW = ACCOUNT_AGENT_RUNS + "/tasks/{id}/disallow";
  public static final String ACCOUNT_ASKING_ALLOW = ACCOUNT_AGENT_RUNS + "/agents/{id}/allow";
  public static final String ACCOUNT_ASKING_DISALLOW = ACCOUNT_AGENT_RUNS + "/agents/{id}/disallow";
  /** The helper's own routes: using its start code, then only with its session. */
  public static final String ACCOUNT_RUNS = ACCOUNT_AGENT_RUNS + "/runs";
  public static final String ACCOUNT_RUN_APPROVE = ACCOUNT_RUNS + "/{id}/approve";
  public static final String ACCOUNT_RUN_DECLINE = ACCOUNT_RUNS + "/{id}/decline";
  public static final String HELPER = API_V1 + "/helper";
  public static final String HELPER_SESSION = HELPER + "/session";
  public static final String HELPER_TASKS = HELPER + "/tasks";
  public static final String HELPER_END = HELPER + "/end";
  public static final String HELPER_WORK = HELPER + "/work";
  public static final String HELPER_RUN_FILES = HELPER + "/runs/{id}/files";
  public static final String HELPER_RUN_PICK_UP = HELPER + "/runs/{id}/pick-up";
  public static final String HELPER_RUN_END = HELPER + "/runs/{id}/end";

  /**
   * POST surfaces throttled for brute-force / oracle abuse (#17).
   * Keep in sync with controller mappings that use these constants.
   */
  public static final Set<String> RATE_LIMITED_POSTS = Set.of(TOOLS_VALIDATE, TOOLS_HASH_PASSWORD,
    TOOLS_VERIFY_PASSWORD, AUTH_REGISTER, AUTH_BOOTSTRAP, REGISTRATION_REQUEST, REGISTRATION_ACTIVATE,
    OWNER_VERIFICATION_REQUEST, OWNER_VERIFICATION_CONFIRM, AUTH_LOGIN, AUTH_LOGOUT_ALL, AUTH_PASSWORD_CHANGE,
    VAULT_EXPORT_PREVIEW, VAULT_EXPORT_DOWNLOAD, VAULT_RESTORE_PREVIEW, VAULT_RESTORE_APPLY, VAULT_BATCH_DELETE,
    VAULT_RECENTLY_DELETED_DELETE, VAULT_HEALTH, BROWSER_BOOTSTRAP, BROWSER_LOGIN, BROWSER_LOGOUT, BROWSER_CLEAR,
    BROWSER_LOGOUT_ALL, BROWSER_PASSWORD, BROWSER_UNLOCK, AUTH_LOGIN_SECOND_FACTOR, BROWSER_LOGIN_SECOND_FACTOR,
    ACCOUNT_SECOND_FACTOR_SETUP, ACCOUNT_SECOND_FACTOR_CONFIRM, ACCOUNT_SECOND_FACTOR_RECOVERY_CODES,
    ACCOUNT_SECOND_FACTOR_DISABLE, ACCOUNT_PASSWORD_POLICY_CONVERT, BROWSER_PASSKEY_CHECK, ACCOUNT_PASSKEYS,
    ACCOUNT_PASSKEYS_OPTIONS, ACCOUNT_PASSKEYS_REQUIRED, ACCOUNT_PASSKEY_RENAME, ACCOUNT_PASSKEY_REMOVE,
    ACCOUNT_PASSWORD_POLICY_PREVIEW, AI_RULES_SUGGEST, ACCOUNT_AI_KEYS, ACCOUNT_AI_KEYS_CONFIRM, ACCOUNT_AI_KEY_REMOVE,
    VAULT_BREACH_CHECK, AI_BREACH_CLEAN, AI_BREACH_READ, ACCOUNT_RUN_TOKENS, RUN_SECRETS, AGENTS_TOKEN, AGENTS_REVOKE,
    ACCOUNT_AGENTS_CHECK, ACCOUNT_AGENTS_APPROVE, ACCOUNT_AGENT_DISCONNECT, ACCOUNT_AGENTS_ADDED,
    ACCOUNT_AGENT_ADDED_REMOVE, VAULT_ITEM_RULES_CORRECT, AI_RULES_READ_ERROR, ACCOUNT_AGENT_RUNS_OPTIONS,
    ACCOUNT_HELPERS_START, ACCOUNT_HELPER_REMOVE, ACCOUNT_TASK_ALLOW, ACCOUNT_TASK_DISALLOW, ACCOUNT_ASKING_ALLOW,
    ACCOUNT_ASKING_DISALLOW, ACCOUNT_RUN_APPROVE, ACCOUNT_RUN_DECLINE, HELPER_SESSION);

  private ApiPaths() {
  }

  public static String vaultItem(String id) {
    return VAULT_ITEMS + "/" + id;
  }

  public static String vaultItemReveal(String id) {
    return vaultItem(id) + "/reveal";
  }
}
