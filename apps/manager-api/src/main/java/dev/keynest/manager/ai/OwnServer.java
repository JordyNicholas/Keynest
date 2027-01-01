package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiProperties;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * One server the operator added (ADR-0042 §4), read from its five environment settings. Nothing else can set one: no
 * page and no account.
 *
 * @param id       with keys, {@code custom-} and the first 25 hex digits of a SHA-256 digest of the address and the
 *                 model, so a key saved for one address is never sent to another (ADR-0041 §3); without keys, only its
 *                 place, because users see the ID and could check guesses of the address against a digest
 * @param identity the digest, which finds a second server with the same address and model
 * @param base     scheme, host, port and base path, with no slash at the end
 * @param needsKey whether each user brings a key; if not, a request that carries one is refused
 */
record OwnServer(String id, String identity, String name, URI base, String model, ServerNetwork network,
  boolean needsKey) {
  private static final int MAX_URL_LENGTH = 300;
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{M}\\p{N}\\p{P}\\p{S} ]{1,40}");
  private static final Pattern PATH = Pattern.compile("(/[a-zA-Z0-9_-][a-zA-Z0-9._-]*)*");
  private static final Pattern NUMBERS = Pattern.compile("[0-9.]+");
  private static final Pattern IPV4 = Pattern.compile("((25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(?!$)|$)){4}");

  /** Which of the five settings is wrong; its value is never named, because it can hold an internal address. */
  static final class Wrong extends Exception {
    private static final long serialVersionUID = 1L;

    Wrong(String setting) {
      super(setting, null, false, false);
    }
  }

  static OwnServer read(int place, AiProperties.OwnServerSettings settings) throws Wrong {
    String name = settings.getName().strip();
    if (!NAME.matcher(name).matches() || name.length() > 40)
      throw new Wrong("NAME");
    ServerNetwork network = switch (settings.getNetwork().strip().toLowerCase(Locale.ROOT)) {
      case "private" -> ServerNetwork.PRIVATE;
      case "public" -> ServerNetwork.PUBLIC;
      default -> throw new Wrong("NETWORK");
    };
    boolean needsKey = switch (settings.getKey().strip().toLowerCase(Locale.ROOT)) {
      case "none" -> false;
      case "user" -> true;
      default -> throw new Wrong("KEY");
    };
    URI base = base(settings.getUrl().strip(), network);
    String model = settings.getModel().strip();
    if (!AiTransport.validBodyModel(model) || runsInTheCloud(model))
      throw new Wrong("MODEL");
    // A public server without a key would answer anyone, and a key on plain http is readable on the network.
    if (network == ServerNetwork.PUBLIC && !needsKey
      || needsKey && "http".equals(base.getScheme()) && !thisMachine(base.getHost()))
      throw new Wrong("KEY");
    String identity = identity(base, model);
    return new OwnServer(needsKey ? "custom-" + identity : "custom-place-" + place, identity, name, base, model,
      network, needsKey);
  }

  /** Ollama's names for models that run on its own servers and not on the operator's. */
  private static boolean runsInTheCloud(String model) {
    String lower = model.toLowerCase(Locale.ROOT);
    return lower.endsWith(":cloud") || lower.endsWith("-cloud");
  }

  private static URI base(String url, ServerNetwork network) throws Wrong {
    if (url.length() > MAX_URL_LENGTH)
      throw new Wrong("URL");
    try {
      URI given = new URI(url);
      String scheme = given.getScheme() == null ? "" : given.getScheme().toLowerCase(Locale.ROOT);
      String host = given.getHost();
      boolean schemeFits = "https".equals(scheme) || "http".equals(scheme) && network == ServerNetwork.PRIVATE;
      if (!schemeFits || host == null || given.getRawUserInfo() != null || given.getRawQuery() != null
        || given.getRawFragment() != null || given.getPort() == 0 || given.getPort() > 65535)
        throw new Wrong("URL");
      String path = given.getRawPath();
      if (path.endsWith("/"))
        path = path.substring(0, path.length() - 1);
      if (!PATH.matcher(path).matches() || path.contains(".."))
        throw new Wrong("URL");
      host = host.toLowerCase(Locale.ROOT);
      InetAddress numbers = numbers(host);
      if (numbers != null && !network.allows(numbers))
        throw new Wrong("URL");
      int port = given.getPort() < 0 ? "https".equals(scheme) ? 443 : 80 : given.getPort();
      return new URI(scheme + "://" + host + ":" + port + path);
    } catch (URISyntaxException unreadable) {
      throw new Wrong("URL");
    }
  }

  /** The address when the host is written as numbers, or null for a name. */
  private static InetAddress numbers(String host) throws Wrong {
    if (host.startsWith("[")) {
      if (host.contains("%"))
        throw new Wrong("URL");
      return ServerNetwork.literal(host);
    }
    if (!NUMBERS.matcher(host).matches())
      return null;
    if (!IPV4.matcher(host).matches())
      throw new Wrong("URL");
    return ServerNetwork.literal(host);
  }

  private static boolean thisMachine(String host) throws Wrong {
    InetAddress numbers = numbers(host);
    return numbers == null ? "localhost".equals(host) : ServerNetwork.loopback(numbers);
  }

  private static String identity(URI base, String model) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
        .digest((base + "\n" + model).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest).substring(0, 25);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 is missing", impossible);
    }
  }

  boolean encrypted() {
    return "https".equals(base.getScheme());
  }

  /** The address can name internal machines, so it stays out of every log (T11). */
  @Override
  public String toString() {
    return "OwnServer[" + id + "]";
  }
}
