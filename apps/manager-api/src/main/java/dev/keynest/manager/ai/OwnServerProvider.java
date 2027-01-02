package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.policy.StatedRules;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * ADR-0042 §4: a server the operator added, which speaks the Chat Completions shape. Its name is looked up and every
 * address in the answer is checked right before each request. Over {@code http} the request then goes to the address
 * that was checked, so nothing is looked up again; over {@code https} the certificate must match the configured name
 * before anything is sent. Its answers pass the same strict checks as any provider's and are never repaired.
 */
final class OwnServerProvider implements AiProvider, AutoCloseable {
  /** A home computer can be slow to load a model. */
  static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(5);

  /** How a name becomes addresses; tests answer in place of DNS. */
  @FunctionalInterface
  interface Lookup {
    InetAddress[] addresses(String host) throws UnknownHostException;
  }

  private final String slot;
  private final OwnServer server;
  private final Lookup lookup;
  private final Duration lookupTimeout;
  private final AiTransport transport;

  /** @param server the server, or null when this place is not set up or set up wrongly */
  OwnServerProvider(int place, OwnServer server) {
    this(place, server, TIMEOUT, InetAddress::getAllByName);
  }

  OwnServerProvider(int place, OwnServer server, Duration timeout, Lookup lookup) {
    this.slot = "custom-place-" + place;
    this.server = server;
    this.lookup = lookup;
    this.lookupTimeout = timeout.compareTo(LOOKUP_TIMEOUT) < 0 ? timeout : LOOKUP_TIMEOUT;
    this.transport = AiTransport.forOwnServer(timeout);
  }

  @Override
  public String id() {
    return server == null ? slot : server.id();
  }

  @Override
  public String name() {
    return server == null ? slot : server.name();
  }

  @Override
  public boolean configured() {
    return server != null;
  }

  @Override
  public String model() {
    return server == null ? "" : server.model();
  }

  @Override
  public boolean needsKey() {
    return server == null || server.needsKey();
  }

  @Override
  public boolean checksKey() {
    return false;
  }

  @Override
  public String ownServer() {
    return server == null ? null : server.network() == ServerNetwork.PRIVATE ? "private" : "public";
  }

  @Override
  public String explain(PolicyFacts facts, ProviderCredential credential) {
    return AiExplanation.read(call(OpenAiProvider.EXPLAIN_INSTRUCTIONS, AiExplanation.input(facts),
      "keynest_policy_explanation", AiExplanation.schema(), credential), credential);
  }

  @Override
  public StatedRules suggestRules(String ruleText, ProviderCredential credential) {
    return RulesFields.read(call(OpenAiProvider.RULES_INSTRUCTIONS, ChatProvider.quoted(ruleText),
      "keynest_password_rules", RulesFields.schema(), credential), credential);
  }

  @Override
  public StatedRules readRulesError(String error, ProviderCredential credential) {
    return RulesFields.read(call(RulesFields.ERROR_INSTRUCTIONS, RulesFields.input(error), "keynest_password_rules",
      RulesFields.schema(), credential), credential);
  }

  @Override
  public BreachFields readBreachNotice(String cleaned, ProviderCredential credential) {
    return BreachFields.read(call(BreachFields.INSTRUCTIONS, BreachFields.input(cleaned), "keynest_breach_notice",
      BreachFields.schema(), credential), credential);
  }

  /** Nothing is asked: these servers have no common address that needs a key, so a key is saved unchecked. */
  @Override
  public KeyCheck check(ProviderCredential credential) {
    return KeyCheck.UNKNOWN;
  }

  private JsonNode call(String instructions, String input, String schemaName, Map<String, Object> schema,
    ProviderCredential credential) {
    if (server == null)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    byte[] request;
    try {
      // Some servers ignore response_format, so the schema is in the instructions as well.
      var body = ChatProvider.body(server.model(), ChatProvider.withSchema(instructions, schema), input, schemaName,
        schema);
      body.put("max_tokens", AiTransport.OUTPUT_TOKENS_WITH_THINKING);
      request = AiJson.MAPPER.writeValueAsBytes(body);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
    Map<String, String> headers = server.needsKey() ? ChatProvider.authorization(credential) : Map.of();
    return transport.post(this::destination, headers, request, answer -> read(answer, credential));
  }

  private JsonNode read(AiTransport.Answer answer, ProviderCredential credential) {
    // Without a key there is none to refuse, so this is the operator's to repair.
    if (!server.needsKey() && (answer.status() == 401 || answer.status() == 403))
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    return ChatProvider.read(answer, credential);
  }

  /** Where the next request goes, after every address behind the server's name was checked. */
  URI destination() {
    URI base = server.base();
    InetAddress[] found = addresses(base.getHost());
    if (found.length == 0)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    for (InetAddress address : found)
      if (!server.network().allows(address)
        || server.needsKey() && !server.encrypted() && !ServerNetwork.loopback(address))
        throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    String host = server.encrypted() ? base.getHost() : written(found[0]);
    return URI.create(base.getScheme() + "://" + host + ":" + base.getPort() + base.getRawPath() + "/chat/completions");
  }

  /** The lookup has no limit of its own, so it runs on a thread of its own and is given up after five seconds at most. */
  private InetAddress[] addresses(String host) {
    var answer = new CompletableFuture<InetAddress[]>();
    Thread.ofPlatform().daemon().name("ai-own-server-lookup").start(() -> {
      try {
        answer.complete(lookup.addresses(host));
      } catch (UnknownHostException | RuntimeException failure) {
        answer.completeExceptionally(failure);
      }
    });
    try {
      return answer.get(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } catch (ExecutionException | TimeoutException unanswered) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
  }

  private static String written(InetAddress address) {
    String numbers = address.getHostAddress();
    if (!(address instanceof Inet6Address))
      return numbers;
    int zone = numbers.indexOf('%');
    return "[" + (zone < 0 ? numbers : numbers.substring(0, zone)) + "]";
  }

  @Override
  public void close() {
    transport.close();
  }
}
