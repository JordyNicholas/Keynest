package dev.keynest.manager.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyOperation;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import dev.keynest.policy.rules.PasswordRulesWriter;
import dev.keynest.policy.schema.PasswordPolicyLoader;
import dev.keynest.policy.schema.PolicyDocumentWriter;
import dev.keynest.policy.schema.PolicyRegistry;
import dev.keynest.policy.schema.PolicySchemaException;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
public class AccountPasswordPolicyService {
  public static final String MODE_DEFAULT = "default";
  public static final String MODE_LENGTH_BLOCKLIST = "length-blocklist";
  public static final String MODE_CUSTOM = "custom";
  static final String CUSTOM_ID_PREFIX = "keynest.account.";
  static final String LENGTH_BLOCKLIST_ID_PREFIX = "keynest.length-blocklist.v1.";
  static final int MAX_BLOCKED_STRINGS = 20;
  static final int MAX_BLOCKED_LENGTH = 64;
  /** Largest policy file the account settings read (ADR-0030 §6). */
  static final int MAX_POLICY_FILE_LENGTH = 16_384;
  private static final String CONVERTED_ID = "keynest.converted";
  static final String EXPORTED_ID = "keynest.exported";
  private static final String POLICY_FILE_DESCRIPTION = "Password rules exported from Keynest account settings.";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final PasswordPolicy LENGTH_BLOCKLIST = PasswordPolicyLoader.loadLengthBlocklist().toRuntimePolicy();

  private final UserAccountRepository users;
  private final PolicyRegistry registry;
  private final Validator validator;
  private final ObjectMapper json = JSON;
  /**
   * Stored rules leave out null fields, so version 1 rules keep the shape that releases before ADR-0030 read; those
   * releases refuse unknown fields, so only accounts holding the preset or version 2 rules need resetting on rollback.
   */
  private static final ObjectWriter STORED = JSON.copy()
    .setDefaultPropertyInclusion(JsonInclude.Value.construct(JsonInclude.Include.NON_NULL, JsonInclude.Include.ALWAYS))
    .writer();

  public AccountPasswordPolicyService(UserAccountRepository users, PolicyRegistry registry, Validator validator) {
    this.users = users;
    this.registry = registry;
    this.validator = validator;
  }

  @Transactional
  public PasswordPolicy effective(UserAccount user) {
    if (user == null)
      return registry.runtime(PasswordPolicy.DEFAULT_POLICY_ID);
    UserAccount current = requireLocked(user);
    return decode(current);
  }

  /**
   * The owner's effective rules for a read-only check, such as the Vault health report (ADR-0028). It takes no
   * policy mutation lock, so it can run inside a read-only transaction on PostgreSQL.
   */
  @Transactional(readOnly = true)
  public PasswordPolicy effectiveForRead(UUID ownerId) {
    UserAccount current = users.findById(ownerId)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
    return decode(current);
  }

  /**
   * The account rules and the site rules switch for saving a Vault item (ADR-0030 §3), under the same lock as
   * {@link #effective}, so a settings change cannot slip between resolving and saving.
   */
  @Transactional
  public AccountRules forItems(UserAccount user) {
    UserAccount current = requireLocked(user);
    return new AccountRules(decode(current), current.isSiteRulesEnabled());
  }

  /** The account rules and the site rules switch for a read-only check, without the policy mutation lock. */
  @Transactional(readOnly = true)
  public AccountRules forItemsRead(UUID ownerId) {
    UserAccount current = users.findById(ownerId)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
    return new AccountRules(decode(current), current.isSiteRulesEnabled());
  }

  /** Metadata inspection does not acquire the policy mutation lock. */
  @Transactional(readOnly = true)
  public View inspect(UserAccount user) {
    return inspect(user.getId());
  }

  @Transactional(readOnly = true)
  public View inspect(UUID ownerId) {
    UserAccount current = users.findById(ownerId)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
    return view(decode(current), current.isSiteRulesEnabled());
  }

  /** The owner's settings as Account settings shows them, under the policy mutation lock. */
  @Transactional
  public View current(UserAccount user) {
    UserAccount current = requireLocked(user);
    return view(decode(current), current.isSiteRulesEnabled());
  }

  private PasswordPolicy decode(UserAccount current) {
    if (current.getPasswordPolicy() == null)
      return registry.runtime(PasswordPolicy.DEFAULT_POLICY_ID);
    try {
      Stored stored = json.readValue(current.getPasswordPolicy(), Stored.class);
      return stored.rules().runtime(stored.id());
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Stored account policy could not be read");
    }
  }

  @Transactional
  public View update(UserAccount user, Settings settings) {
    UserAccount current = requireLocked(user);
    if (settings.mode() == null && settings.siteRules() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        "Choose default, length and blocklist, or custom password rules");
    }
    if (settings.siteRules() != null) {
      current.setSiteRulesEnabled(settings.siteRules());
    }
    if (settings.mode() == null) {
      if (settings.rules() != null || settings.bannedSubstrings() != null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Choose default, length and blocklist, or custom password rules");
      }
    } else if (MODE_DEFAULT.equals(settings.mode())) {
      current.setPasswordPolicy(null);
    } else if (MODE_CUSTOM.equals(settings.mode()) && settings.rules() != null) {
      Rules rules = settings.rules();
      rules.runtime("custom-check");
      store(current, new Stored(CUSTOM_ID_PREFIX + user.getId() + "." + UUID.randomUUID(), rules));
    } else if (MODE_LENGTH_BLOCKLIST.equals(settings.mode()) && settings.rules() == null) {
      List<String> blocked = settings.bannedSubstrings() != null
        ? settings.bannedSubstrings()
        : decode(current).bannedSubstrings();
      String id = LENGTH_BLOCKLIST_ID_PREFIX + user.getId() + "." + UUID.randomUUID();
      Rules rules = Rules.from(lengthBlocklist(id, blocked));
      store(current, new Stored(id, rules));
    } else {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        "Choose default, length and blocklist, or custom password rules");
    }
    users.saveAndFlush(current);
    return view(decode(current), current.isSiteRulesEnabled());
  }

  /**
   * ADR-0039 §1: the account rules and site rules switch that saving {@code settings} would give, built the same way
   * as {@link #update} but stored nowhere and without the policy mutation lock. Refuses what saving would refuse.
   */
  @Transactional(readOnly = true)
  public AccountRules draft(UUID ownerId, Settings settings) {
    UserAccount current = users.findById(ownerId)
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
    if (settings.mode() == null && settings.siteRules() == null) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        "Choose default, length and blocklist, or custom password rules");
    }
    boolean siteRules = settings.siteRules() != null ? settings.siteRules() : current.isSiteRulesEnabled();
    PasswordPolicy policy;
    if (settings.mode() == null) {
      if (settings.rules() != null || settings.bannedSubstrings() != null) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Choose default, length and blocklist, or custom password rules");
      }
      policy = decode(current);
    } else if (MODE_DEFAULT.equals(settings.mode())) {
      policy = registry.runtime(PasswordPolicy.DEFAULT_POLICY_ID);
    } else if (MODE_CUSTOM.equals(settings.mode()) && settings.rules() != null) {
      policy = settings.rules().runtime(CUSTOM_ID_PREFIX + ownerId + ".draft");
    } else if (MODE_LENGTH_BLOCKLIST.equals(settings.mode()) && settings.rules() == null) {
      List<String> blocked = settings.bannedSubstrings() != null
        ? settings.bannedSubstrings()
        : decode(current).bannedSubstrings();
      policy = lengthBlocklist(LENGTH_BLOCKLIST_ID_PREFIX + ownerId + ".draft", blocked);
    } else {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
        "Choose default, length and blocklist, or custom password rules");
    }
    return new AccountRules(policy, siteRules);
  }

  /**
   * Whether two policies check passwords the same way: the same rules, and the operator's common-password list
   * applying to both or neither (ADR-0039 §1). Their IDs may differ.
   */
  public static boolean sameRules(PasswordPolicy first, PasswordPolicy second) {
    // The expiry window doesn't change whether a password passes, so a draft that changes only it affects no item.
    return checked(Rules.from(first)).equals(checked(Rules.from(second)))
      && PasswordChecks.appliesTo(first) == PasswordChecks.appliesTo(second);
  }

  private static Rules checked(Rules rules) {
    return new Rules(rules.minLength(), rules.maxLength(), rules.requireUpper(), rules.requireLower(),
      rules.requireDigit(), rules.requireSymbol(), rules.minCategories(), rules.excludeAmbiguous(),
      rules.forbidWhitespace(), rules.forbidUsernameSubstring(), rules.bannedSubstrings(), rules.bannedRegexes(), null,
      rules.characterSets(), rules.maxConsecutive());
  }

  /** Whether the operator's common-password list applies under both account policies or neither (ADR-0030 §5). */
  public static boolean sameCommonList(PasswordPolicy first, PasswordPolicy second) {
    return PasswordChecks.appliesTo(first) == PasswordChecks.appliesTo(second);
  }

  private void store(UserAccount current, Stored stored) {
    try {
      current.setPasswordPolicy(STORED.writeValueAsString(stored));
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Account policy could not be saved");
    }
  }

  /** The length and blocklist preset (ADR-0030 §5) with the owner's blocked strings. */
  private PasswordPolicy lengthBlocklist(String id, List<String> blocked) {
    if (blocked.size() > MAX_BLOCKED_STRINGS
      || blocked.stream().anyMatch(text -> text == null || text.isEmpty() || text.length() > MAX_BLOCKED_LENGTH)) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid password policy settings");
    }
    PasswordPolicy preset = LENGTH_BLOCKLIST;
    return PasswordPolicy.builder().id(id).minLength(preset.minLength()).maxLength(preset.maxLength())
      .requireUpper(preset.requireUpper()).requireLower(preset.requireLower()).requireDigit(preset.requireDigit())
      .requireSymbol(preset.requireSymbol()).minCategories(preset.minCategories())
      .excludeAmbiguous(preset.excludeAmbiguous()).forbidWhitespace(preset.forbidWhitespace())
      .forbidUsernameSubstring(preset.forbidUsernameSubstring()).maxAgeDays(preset.maxAgeDays())
      .bannedSubstrings(blocked.stream().distinct().toList()).bannedRegexes(preset.bannedRegexes())
      .characterRules(preset.characterRules()).maxConsecutive(preset.maxConsecutive()).build();
  }

  /**
   * Converts between a policy file, a site rules string and the account's rules (ADR-0030 §7). Stores nothing: the
   * result shows what saving would keep, and the owner saves with {@link #update}.
   */
  @Transactional(readOnly = true)
  public Converted convert(UUID ownerId, ConvertRequest request) {
    PasswordPolicy account = effectiveForRead(ownerId);
    boolean fromFile = request.policyFile() != null;
    boolean fromSite = request.siteRules() != null;
    if (fromFile && fromSite) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Convert a policy file or site rules, not both");
    }
    if (fromSite) {
      PasswordRules.Converted converted;
      List<String> notes;
      try {
        PasswordRulesParser.Parsed parsed = PasswordRulesParser.parse(request.siteRules());
        notes = parsed.notes();
        converted = parsed.rules().toPolicy(CONVERTED_ID, account);
      } catch (IllegalArgumentException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
          "Those site rules could not be read: " + invalid.getMessage());
      }
      return converted(converted.policy(), notes, converted.fromAccount(), converted.notKept());
    }
    PasswordPolicy policy = account;
    if (fromFile) {
      try {
        policy = PasswordPolicyLoader
          .load(new ByteArrayInputStream(request.policyFile().getBytes(StandardCharsets.UTF_8))).toRuntimePolicy();
      } catch (PolicySchemaException invalid) {
        // A fixed reason: the loader's message can name properties from the uploaded file.
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "That policy file could not be read");
      }
    }
    return converted(policy, List.of(), List.of(), List.of());
  }

  private Converted converted(PasswordPolicy policy, List<String> notes, List<String> fromAccount,
    List<String> notKept) {
    Rules rules = Rules.from(policy);
    List<String> problems = new ArrayList<>(validator.validate(rules).stream()
      .map(violation -> violation.getPropertyPath().toString().replaceAll("\\[.*", "")).distinct().sorted().toList());
    if (rules.bannedRegexes().stream().anyMatch(regex -> !PasswordRulesWriter.REPEAT_REGEX.equals(regex))
      && !problems.contains("bannedRegexes")) {
      problems.add("bannedRegexes");
    }
    String siteRules = null;
    List<String> notCarried = List.of();
    try {
      PasswordRulesWriter.Written written = PasswordRulesWriter.write(policy);
      siteRules = written.rules();
      notCarried = written.notCarried();
    } catch (IllegalArgumentException tooManyGroups) {
      notCarried = List.of("characterSets");
    }
    String policyFile = null;
    try {
      // A neutral ID: stored IDs name the account, and a policy file is meant to be passed on. Loading ignores it.
      policyFile = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(PolicyDocumentWriter
        .write(policy, POLICY_FILE_DESCRIPTION, List.of(PolicyOperation.values())).put("id", EXPORTED_ID));
    } catch (IllegalArgumentException noDocumentForm) {
      // An expiry above 3650 days has no policy file form; the account can still hold it.
    } catch (JsonProcessingException unexpected) {
      throw new IllegalStateException("Policy file could not be written");
    }
    return new Converted(rules, siteRules, notCarried, policyFile, notes, fromAccount, notKept, List.copyOf(problems));
  }

  /** Rules alone, as the public policy endpoint shows them; the site rules switch is an account setting. */
  public View view(PasswordPolicy policy) {
    return view(policy, true);
  }

  View view(PasswordPolicy policy, boolean siteRules) {
    return new View(policy.id(), modeOf(policy.id()), Rules.from(policy), siteRules);
  }

  /** The settings mode a policy ID stands for. */
  static String modeOf(String policyId) {
    if (policyId.startsWith(LENGTH_BLOCKLIST_ID_PREFIX)) {
      return MODE_LENGTH_BLOCKLIST;
    }
    if (policyId.startsWith(CUSTOM_ID_PREFIX)) {
      return MODE_CUSTOM;
    }
    return MODE_DEFAULT;
  }

  private UserAccount requireLocked(UserAccount user) {
    return users.findForPolicyUpdate(user.getId())
      .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid session"));
  }

  /** {@code siteRules}: whether Vault items with a listed site use that site's published rules (ADR-0030 §3). */
  /**
   * The owner's rules as settings show them. {@code aiRulesSuggest} says whether Manager Web may offer rules suggested
   * from pasted text (ADR-0039 §2), {@code aiRulesError} the same for a website's pasted error (ADR-0046 §1),
   * {@code aiBreachHelper} the same for a pasted breach notice (ADR-0045 §6), and
   * {@code aiProviders} which AI providers it may offer (ADR-0040 §2); they are set only on the owner's own settings
   * read, and {@code aiProviders} is left out when none is offered.
   */
  public record View(String id, String mode, Rules rules, boolean siteRules,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean aiRulesSuggest,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean aiRulesError,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Boolean aiBreachHelper,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) java.util.List<dev.keynest.manager.config.AiOffer.Provider> aiProviders) {
    public View(String id, String mode, Rules rules, boolean siteRules) {
      this(id, mode, rules, siteRules, null, null, null, null);
    }

    public View withAi(dev.keynest.manager.config.AiOffer offer) {
      var providers = offer.providers();
      return new View(id, mode, rules, siteRules, offer.rulesSuggest(), offer.rulesError(), offer.breachHelper(),
        providers.isEmpty() ? null : providers);
    }
  }

  /** The account's own rules and whether site rules apply to Vault items. */
  public record AccountRules(PasswordPolicy policy, boolean siteRules) {
  }
  public record Stored(String id, Rules rules) {
  }

  /**
   * New account settings. {@code rules} goes with the custom mode; {@code bannedSubstrings} with the length and
   * blocklist mode, which keeps the current blocked strings when it is left out. {@code siteRules} turns site rules
   * for Vault items on or off; left out, it stays as it is. A request with only {@code siteRules} leaves the rules
   * as they are.
   */
  public record Settings(String mode, @Valid Rules rules,
    @Size(max = MAX_BLOCKED_STRINGS) List<@NotNull @Size(min = 1, max = MAX_BLOCKED_LENGTH) String> bannedSubstrings,
    Boolean siteRules) {
    /** Default or custom settings, without the preset's blocked strings. */
    public Settings(String mode, Rules rules) {
      this(mode, rules, null, null);
    }

    public Settings(String mode, Rules rules, List<String> bannedSubstrings) {
      this(mode, rules, bannedSubstrings, null);
    }
  }

  /** What to convert: a policy file, a site rules string, or neither for the account's own rules. */
  public record ConvertRequest(@Size(max = MAX_POLICY_FILE_LENGTH) String policyFile,
    @Size(max = PasswordRulesParser.MAX_INPUT_LENGTH) String siteRules) {
  }

  /**
   * A conversion result. {@code rules} is what saving as custom rules would store; {@code accountProblems} names the
   * fields a Keynest account cannot hold as they are, so saving them would be refused. {@code siteRules} and
   * {@code policyFile} are the same rules in the other two forms, with {@code notCarried} naming what the site rules
   * string cannot say; {@code policyFile} is {@code null} when the rules have no policy file form. From site rules,
   * {@code notes} lists what the reader skipped, {@code fromAccount} the account fields kept and {@code notKept} the
   * account fields that gave way to the site.
   */
  public record Converted(Rules rules, String siteRules, List<String> notCarried, String policyFile, List<String> notes,
    List<String> fromAccount, List<String> notKept, List<String> accountProblems) {
  }

  /** Version 2 character sets: class names and {@code {"custom": "..."}} members, as in a policy file. */
  public record CharacterSets(@NotNull @Size(min = 1, max = 5) List<@NotNull Object> allowed,
    @Size(max = CharacterRules.MAX_REQUIRED_GROUPS) List<@NotNull @Size(min = 1, max = 5) List<@NotNull Object>> required) {
    CharacterRules toRules() {
      ObjectNode node = JSON.createObjectNode();
      node.set("allowed", JSON.valueToTree(allowed));
      if (required != null) {
        node.set("required", JSON.valueToTree(required));
      }
      try {
        return PasswordPolicyLoader.characterRules(node);
      } catch (PolicySchemaException | IllegalArgumentException invalid) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid password policy settings");
      }
    }

    static CharacterSets from(CharacterRules rules) {
      if (rules == null) {
        return null;
      }
      return JSON.convertValue(PolicyDocumentWriter.characterSets(rules), CharacterSets.class);
    }
  }
  public record Rules(@Min(8) @Max(128) int minLength, @Min(8) @Max(128) int maxLength, boolean requireUpper,
    boolean requireLower, boolean requireDigit, boolean requireSymbol, @Min(0) @Max(4) int minCategories,
    boolean excludeAmbiguous, boolean forbidWhitespace, boolean forbidUsernameSubstring,
    @NotNull @Size(max = 20) List<@NotNull @Size(min = 1, max = 64) String> bannedSubstrings,
    @NotNull @Size(max = 1) List<@NotNull @Size(max = 32) String> bannedRegexes, @Min(1) @Max(36500) Integer maxAgeDays,
    @Valid CharacterSets characterSets,
    @Min(PasswordPolicy.MIN_MAX_CONSECUTIVE) @Max(PasswordPolicy.MAX_MAX_CONSECUTIVE) Integer maxConsecutive) {
    /** Version 1 rules: no character sets and no run limit. */
    public Rules(int minLength, int maxLength, boolean requireUpper, boolean requireLower, boolean requireDigit,
      boolean requireSymbol, int minCategories, boolean excludeAmbiguous, boolean forbidWhitespace,
      boolean forbidUsernameSubstring, List<String> bannedSubstrings, List<String> bannedRegexes, Integer maxAgeDays) {
      this(minLength, maxLength, requireUpper, requireLower, requireDigit, requireSymbol, minCategories,
        excludeAmbiguous, forbidWhitespace, forbidUsernameSubstring, bannedSubstrings, bannedRegexes, maxAgeDays, null,
        null);
    }

    PasswordPolicy runtime(String id) {
      if (minLength > maxLength
        || bannedRegexes.stream().anyMatch(regex -> !PasswordRulesWriter.REPEAT_REGEX.equals(regex))) {
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid password policy settings");
      }
      try {
        return PasswordPolicy.builder().id(id).minLength(minLength).maxLength(maxLength).requireUpper(requireUpper)
          .requireLower(requireLower).requireDigit(requireDigit).requireSymbol(requireSymbol)
          .minCategories(minCategories).excludeAmbiguous(excludeAmbiguous).forbidWhitespace(forbidWhitespace)
          .forbidUsernameSubstring(forbidUsernameSubstring).bannedSubstrings(bannedSubstrings)
          .bannedRegexes(bannedRegexes).maxAgeDays(maxAgeDays)
          .characterRules(characterSets == null ? null : characterSets.toRules()).maxConsecutive(maxConsecutive)
          .build();
      } catch (IllegalArgumentException impossible) {
        // For example a required character group with no allowed character: no password could meet the rules.
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid password policy settings");
      }
    }

    static Rules from(PasswordPolicy policy) {
      return new Rules(policy.minLength(), policy.maxLength(), policy.requireUpper(), policy.requireLower(),
        policy.requireDigit(), policy.requireSymbol(), policy.minCategories(), policy.excludeAmbiguous(),
        policy.forbidWhitespace(), policy.forbidUsernameSubstring(), policy.bannedSubstrings(), policy.bannedRegexes(),
        policy.maxAgeDays(), CharacterSets.from(policy.characterRules()), policy.maxConsecutive());
    }
  }
}
