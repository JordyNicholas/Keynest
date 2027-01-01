package dev.keynest.manager.agent;

import dev.keynest.manager.policy.SiteRulesCatalog;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyExplainer;
import dev.keynest.policy.PolicyExplanation;
import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import dev.keynest.policy.rules.PasswordRulesWriter;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * What the three tools answer (ADR-0044 §1). Every answer comes from data shipped in this release: this class has no
 * way to reach an account, the Vault or a setting, and two owners asking the same question get the same answer. The one
 * input, a domain, is looked up in memory and never fetched, kept, logged or repeated.
 */
@Service
public class AgentTools {
  /** The MCP versions Keynest answers, newest first. */
  public static final List<String> VERSIONS = List.of("2026-07-28", "2025-11-25");

  /** A tool's answer: data, or a fixed text the agent can correct itself by. */
  public record Answer(Map<String, Object> data, String error) {
    public Answer {
      // Map.copyOf would refuse the nulls that say "not listed".
      data = data == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(data));
    }
  }

  private static final String DOMAIN_NEEDED = "Give one argument, domain: a plain lower-case host name such as "
    + "example.com, without https://, a path, a port or an IP address.";
  private static final String NO_ARGUMENTS = "This tool takes no arguments.";

  private final SiteRulesCatalog sites;
  private final Map<String, Object> builtIn;
  private final Map<String, Object> status;

  AgentTools(SiteRulesCatalog sites) {
    this.sites = sites;
    this.builtIn = Map.of("policies", policies());
    Map<String, Object> facts = new LinkedHashMap<>();
    facts.put("tools", Arrays.stream(AgentTool.values()).map(AgentTool::wireName).toList());
    facts.put("protocolVersions", VERSIONS);
    facts.put("websiteListDate", sites.dataset());
    facts.put("limits",
      List.of("This connection cannot read the Vault: no passwords, names, addresses, usernames or counts.",
        "No tool takes, checks, creates or returns a password or any other secret.", "Every tool only reads."));
    this.status = Collections.unmodifiableMap(facts);
  }

  /** {@code arguments} is the call's own object, or empty. */
  public Answer call(AgentTool tool, Map<String, Object> arguments) {
    return switch (tool) {
      case BUILTIN_RULES -> arguments.isEmpty() ? new Answer(builtIn, null) : new Answer(null, NO_ARGUMENTS);
      case STATUS -> arguments.isEmpty() ? new Answer(status, null) : new Answer(null, NO_ARGUMENTS);
      case WEBSITE_RULES -> arguments.size() == 1 && arguments.get("domain") instanceof String domain
        && SiteRulesCatalog.isPlainHost(domain) ? new Answer(website(domain), null) : new Answer(null, DOMAIN_NEEDED);
    };
  }

  private Map<String, Object> website(String domain) {
    SiteRulesCatalog.Site site = sites.find("https://" + domain).orElse(null);
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("listed", site != null);
    // The list's own name for the site, which can be a parent of the domain asked for.
    answer.put("matchedDomain", site == null ? null : site.domain());
    answer.put("passwordRules", site == null ? null : site.text());
    answer.put("minLength", site == null ? null : site.rules().minLength());
    answer.put("maxLength", site == null ? null : site.rules().maxLength());
    answer.put("changePasswordPage", sites.listedChangePasswordPage(domain));
    answer.put("listDate", sites.dataset());
    return answer;
  }

  private static List<Map<String, Object>> policies() {
    List<PasswordPolicy> policies = new ArrayList<>();
    policies.add(PasswordPolicyLoader.loadDefault().toRuntimePolicy());
    policies.add(PasswordPolicyLoader.loadLengthBlocklist().toRuntimePolicy());
    for (CredentialKind kind : CredentialKind.values())
      if (kind.policyId().isPresent())
        policies.add(CredentialKinds.policy(kind));
    return policies.stream().map(AgentTools::policy).toList();
  }

  private static Map<String, Object> policy(PasswordPolicy policy) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("id", policy.id());
    view.put("rules",
      PolicyExplainer.explain(policy).rules().stream().map(PolicyExplanation.ExplainedRule::message).toList());
    PasswordRulesWriter.Written written;
    try {
      written = PasswordRulesWriter.write(policy);
    } catch (IllegalArgumentException notExpressible) {
      written = null;
    }
    view.put("passwordRules", written == null ? null : written.rules());
    view.put("notInPasswordRules", written == null ? List.of() : written.notCarried());
    return Collections.unmodifiableMap(view);
  }
}
