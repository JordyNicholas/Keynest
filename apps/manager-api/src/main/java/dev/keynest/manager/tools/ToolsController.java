package dev.keynest.manager.tools;

import dev.keynest.generate.PasswordGenerator;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.http.SecretBody;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.policy.PasswordChecks;
import dev.keynest.manager.config.PublicToolsProperties;
import dev.keynest.manager.config.ToolsDemoProperties;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.keyring.KeyringFile;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PolicyOperation;
import dev.keynest.policy.ValidationResult;
import dev.keynest.policy.kind.CredentialKind;
import dev.keynest.policy.kind.CredentialKinds;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealEnvelope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;

/**
* Thin HTTP façade over Keynest libs — Manager dogfoods the same tools external services will use.
*/
@RestController
@RequestMapping(path = ApiPaths.TOOLS, produces = MediaType.APPLICATION_JSON_VALUE)
public class ToolsController {

  // Keep public verification within the work budget of a Manager-generated hash.
  private static final int MAX_VERIFY_MEMORY_KIB = 64 * 1024;
  private static final int MAX_VERIFY_ITERATIONS = 3;
  private static final int MAX_VERIFY_PARALLELISM = 1;
  private static final Pattern ARGON2ID_HASH = Pattern
    .compile("\\$argon2id\\$(?:v=(?:16|19)\\$)?m=([1-9][0-9]{0,4}),t=([1-9][0-9]?),p=([1-9][0-9]?)"
      + "\\$[A-Za-z0-9+/]{11,86}\\$[A-Za-z0-9+/]{6,86}");

  private final AccountPasswordPolicyService accountPolicies;
  private final PasswordChecks checks;
  private final PasswordPolicy defaultPolicy;
  private final PasswordGenerator generator;
  private final KeynestSeal seal;
  private final PasswordHashingService passwords;
  private final ClientIpResolver clients;
  private final ToolsDemoProperties demoProperties;
  private final PublicToolsProperties.Access access;
  private final byte[] demoKey;
  private final KeyringRuntime keyring;
  private final boolean environmentDemoKey;

  public ToolsController(PasswordPolicy defaultPolicy, PasswordGenerator generator, KeynestSeal seal,
    PasswordHashingService passwords, ToolsDemoProperties demoProperties, AccountPasswordPolicyService accountPolicies,
    ClientIpResolver clients, PasswordChecks checks, PublicToolsProperties publicTools, KeyringRuntime keyring,
    VaultKeyProperties vaultProperties) {
    this.access = publicTools.getPublicAccess();
    this.keyring = keyring;
    this.environmentDemoKey = VaultKeyProperties.DEMO_KEY_HEX.equalsIgnoreCase(vaultProperties.getKeyHex());
    this.clients = clients;
    this.checks = checks;
    this.accountPolicies = accountPolicies;
    this.defaultPolicy = defaultPolicy;
    this.generator = generator;
    this.seal = seal;
    this.passwords = passwords;
    this.demoProperties = demoProperties;
    // Parse demo DEK only when the gate is on — docker/prod leave enabled=false with no key.
    this.demoKey = this.setKey();
  }

  /**
   * Public and unauthenticated. ADR-0033 §5, T08: {@code demoKey} says whether the vault reads with the public demo key
   * (a demo-marked keyring, or the demo environment key with the keyring off) and {@code developmentTools} whether the
   * demo seal and open answer, so the HTTPS ingress checker can fail a real host that has either. Neither names a key.
   */
  @GetMapping("/health")
  public Map<String, Object> health() {
    return Map.of("status", "ok", "product", "keynest-manager-api", "policyId", defaultPolicy.id(), "demoKey",
      demoVaultKey(), "developmentTools", demoProperties.isEnabled() && access != PublicToolsProperties.Access.OFF);
  }

  private boolean demoVaultKey() {
    if (keyring.enabled())
      return keyring.keyring().map(KeyringFile::containsDemoKey).orElse(false);
    return environmentDemoKey;
  }

  @GetMapping("/policy")
  public org.springframework.http.ResponseEntity<Map<String, Object>> policy(
    @RequestParam(name = "policyId", required = false) String policyId, HttpServletRequest http) {
    PasswordPolicy policy = effectivePolicy(http, policyId);
    var view = accountPolicies.view(policy);
    return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
      .body(Map.of("id", view.id(), "version", 1, "description", "Selected password policy", "appliesTo",
        java.util.List.of("generate", "create", "update", "rotate"), "rules", view.rules()));
  }

  @PostMapping("/validate")
  public Map<String, Object> validate(@RequestBody ValidateRequest request,
    @RequestParam(name = "operation", defaultValue = "update") String operation, HttpServletRequest http) {
    requireToolsOpen(http);
    PolicyOperation op = PolicyOperation.fromWire(operation);
    CredentialKind kind = kindOf(request.kind());
    if (kind != CredentialKind.LOGIN) {
      // ADR-0031 §7: a kind's own built-in rules; the account's rules do not apply to it.
      PasswordPolicy rules = kindRules(kind, request.policyId());
      ValidationResult checked = CredentialKinds.validate(kind, request.password(), request.usernameOrEmail());
      return Map.of("valid", checked.valid(), "violations", checked.violations(), "policyId", rules.id(), "operation",
        op.wireValue(), "kind", kind.wireValue());
    }
    PasswordPolicy policy = effectivePolicy(http, request.policyId());
    ValidationResult result = checks.validate(request.password(), policy, request.usernameOrEmail());
    return Map.of("valid", result.valid(), "violations", result.violations(), "policyId", policy.id(), "operation",
      op.wireValue());
  }

  @PostMapping("/generate")
  public Map<String, Object> generate(@RequestParam(name = "policyId", required = false) String policyId,
    @RequestParam(name = "kind", required = false) String kindName, HttpServletRequest http) {
    requireToolsOpen(http);
    CredentialKind kind = kindOf(kindName);
    if (kind != CredentialKind.LOGIN) {
      // ADR-0031 §1: only kinds Keynest generates; tokens, keys and codes come from their issuer.
      PasswordPolicy rules = kindRules(kind, policyId);
      if (!kind.generated())
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Keynest does not generate this kind");
      String secret = generator.generate(CredentialKinds.generationPolicy(kind));
      return SecretBody.of("password", secret, "valid", CredentialKinds.validate(kind, secret, null).valid(),
        "policyId", rules.id(), "kind", kind.wireValue());
    }
    PasswordPolicy policy = effectivePolicy(http, policyId);
    String password = generator.generate(policy);
    return SecretBody.of("password", password, "valid", checks.validate(password, policy, null).valid(), "policyId",
      policy.id());
  }

  private static CredentialKind kindOf(String requested) {
    if (requested == null || requested.isBlank())
      return CredentialKind.LOGIN;
    try {
      return CredentialKind.fromWire(requested);
    } catch (IllegalArgumentException unknown) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown item kind");
    }
  }

  private static PasswordPolicy kindRules(CredentialKind kind, String requestedId) {
    PasswordPolicy rules = CredentialKinds.policy(kind);
    if (requestedId != null && !requestedId.isBlank() && !rules.id().equals(requestedId))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Password policy changed. Reload the form.");
    return rules;
  }

  private PasswordPolicy effectivePolicy(HttpServletRequest http, String requestedId) {
    // Central authentication resolved the optional owner (bearer, or a CSRF-checked browser session); null = anonymous.
    PasswordPolicy policy = accountPolicies.effective(RequestOwner.optional(http));
    if (requestedId != null && !requestedId.isBlank() && !policy.id().equals(requestedId)) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Password policy changed. Reload the form.");
    }
    return policy;
  }

  @PostMapping("/seal")
  public Map<String, Object> seal(@RequestBody SealRequest request, HttpServletRequest http) {
    requireToolsOpen(http);
    requireDemoEnabled();
    byte[] aad = defaultPolicy.id().getBytes(StandardCharsets.UTF_8);
    SealEnvelope envelope = seal.seal(request.plaintext().getBytes(StandardCharsets.UTF_8), demoKey,
      demoProperties.getKeyId(), aad);
    // The demo key is public, so the envelope is as good as the plaintext: print neither.
    return SecretBody.of("envelopeBase64", Base64.getUrlEncoder().withoutPadding().encodeToString(envelope.toBytes()),
      "fingerprint", seal.fingerprint(envelope), "policyId", defaultPolicy.id());
  }

  @PostMapping("/open")
  public Map<String, Object> open(@RequestBody OpenRequest request, HttpServletRequest http) {
    requireToolsOpen(http);
    requireDemoEnabled();
    byte[] raw = Base64.getUrlDecoder().decode(request.envelopeBase64());
    SealEnvelope envelope = SealEnvelope.fromBytes(raw);
    byte[] aad = defaultPolicy.id().getBytes(StandardCharsets.UTF_8);
    byte[] plaintext = seal.open(envelope, demoKey, aad);
    return SecretBody.of("plaintext", new String(plaintext, StandardCharsets.UTF_8), "fingerprint",
      seal.fingerprint(envelope));
  }

  @PostMapping("/hash-password")
  public Map<String, Object> hashPassword(@RequestBody HashRequest request, HttpServletRequest http) {
    requireToolsOpen(http);
    if (request == null || request.password() == null) {
      // Reject before taking a hashing slot; a missing password is a client error, not a server failure (#434).
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid request");
    }
    String hash = passwords.hash(PasswordHashingService.Work.anonymous(clients.resolve(http)), request.password());
    return SecretBody.of("hash", hash, "algorithm", "argon2id");
  }

  @PostMapping("/verify-password")
  public Map<String, Object> verifyPassword(@RequestBody VerifyRequest request, HttpServletRequest http) {
    requireToolsOpen(http);
    boolean ok = request.password() != null && isSupportedPasswordHash(request.hash()) && passwords
      .verify(PasswordHashingService.Work.anonymous(clients.resolve(http)), request.password(), request.hash());
    return Map.of("valid", ok);
  }

  private static boolean isSupportedPasswordHash(String hash) {
    if (hash == null) {
      return false;
    }
    var costs = ARGON2ID_HASH.matcher(hash);
    return costs.matches() && Integer.parseInt(costs.group(1)) <= MAX_VERIFY_MEMORY_KIB
      && Integer.parseInt(costs.group(2)) <= MAX_VERIFY_ITERATIONS
      && Integer.parseInt(costs.group(3)) <= MAX_VERIFY_PARALLELISM;
  }

  /** {@code kind} names a credential kind (ADR-0031 §7); a login is checked against the account rules. */
  public record ValidateRequest(@NotBlank String password, String usernameOrEmail, String policyId, String kind) {
    @Override
    public String toString() {
      return "ValidateRequest[redacted]";
    }
  }

  public record SealRequest(@NotBlank String plaintext) {
    @Override
    public String toString() {
      return "SealRequest[redacted]";
    }
  }

  public record OpenRequest(@NotBlank String envelopeBase64) {
  }

  public record HashRequest(@NotBlank String password) {
    @Override
    public String toString() {
      return "HashRequest[redacted]";
    }
  }

  public record VerifyRequest(@NotBlank String password, @NotBlank String hash) {
    @Override
    public String toString() {
      return "VerifyRequest[redacted]";
    }
  }

  /**
   * ADR-0033 §5 (T10): {@code KEYNEST_PUBLIC_TOOLS}. Off hides the tools that take or return a password; signed-in
   * keeps them for an owner that central authentication resolved (a bearer, or a CSRF-checked browser session).
   */
  private void requireToolsOpen(HttpServletRequest http) {
    if (access == PublicToolsProperties.Access.OFF)
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "the password tools are turned off");
    if (access == PublicToolsProperties.Access.SIGNED_IN && RequestOwner.optional(http) == null)
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "sign in to use the password tools");
  }

  private void requireDemoEnabled() {
    if (!demoProperties.isEnabled()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "tools demo seal/open is disabled");
    }
  }

  private byte[] setKey() {
    if (demoProperties.isEnabled()) {
      byte[] key = HexFormat.of().parseHex(demoProperties.getKeyHex());
      if (key.length != 32) {
        throw new IllegalStateException("keynest.tools.demo.key-hex must decode to 32 bytes");
      }
      return key;
    } else {
      return new byte[0];
    }
  }
}
