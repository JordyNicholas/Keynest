package dev.keynest.cli;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** The one request {@code keynest run} makes (ADR-0043 §4 and §7), and what its answers mean. */
final class KeynestServer {
  static final String URL = "KEYNEST_URL";
  static final String CA_FILE = "KEYNEST_CA_FILE";
  private static final Set<String> SAME_MACHINE = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
  private static final int MAX_SECRETS = 25;
  private static final int MAX_BYTES = 4 * 1024 * 1024;

  private final URI route;
  private final String caFile;
  private final Duration patience;

  private KeynestServer(URI route, String caFile, Duration patience) {
    this.route = route;
    this.caFile = caFile;
    this.patience = patience;
  }

  static KeynestServer from(Host host, Duration patience) throws RunFailure {
    return new KeynestServer(route(host.variable(URL)), host.variable(CA_FILE), patience);
  }

  static URI route(String address) throws RunFailure {
    if (address == null)
      throw new RunFailure("no address. Set " + URL + " to your Keynest's, such as https://keynest.example.com");
    URI uri;
    try {
      uri = new URI(address.strip());
    } catch (URISyntaxException malformed) {
      throw new RunFailure(URL + " isn't a web address");
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (uri.getHost() == null || !scheme.equals("https") && !scheme.equals("http"))
      throw new RunFailure(URL + " isn't a web address. It starts with https://");
    if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null)
      throw new RunFailure(URL + " may hold only the address, without a user name, ? or #");
    if (scheme.equals("http") && !SAME_MACHINE.contains(uri.getHost().toLowerCase(Locale.ROOT)))
      throw new RunFailure(URL + " must start with https://. Plain http works only for this machine itself");
    String base = uri.toString();
    while (base.endsWith("/"))
      base = base.substring(0, base.length() - 1);
    return URI.create(base + "/api/v1/run/secrets");
  }

  /** The token's secrets. One try, with {@code patience} for everything, so a sleeping server has time to start. */
  List<Secret> secrets(String token) throws RunFailure {
    var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
      .connectTimeout(patience);
    if (caFile != null)
      client.sslContext(trusting(caFile));
    var request = HttpRequest.newBuilder(route).timeout(patience).header("Authorization", "Bearer " + token)
      .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.noBody()).build();
    // The limit holds for a slow body too, which the request's own timeout doesn't cover.
    var pending = client.build().sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
      .thenApplyAsync(answer -> {
        try (InputStream body = answer.body()) {
          return new Answer(answer.statusCode(), answer.headers().firstValue("Retry-After").orElse(""),
            body.readNBytes(MAX_BYTES + 1));
        } catch (IOException broken) {
          throw new java.io.UncheckedIOException(broken);
        }
      });
    try {
      return understood(pending.get(patience.toMillis(), TimeUnit.MILLISECONDS));
    } catch (TimeoutException slow) {
      throw new RunFailure("Keynest didn't answer within " + patience.toSeconds() + " seconds. Nothing was started");
    } catch (ExecutionException failed) {
      throw new RunFailure(unreachable(failed));
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new RunFailure("stopped");
    }
  }

  private record Answer(int status, String retryAfter, byte[] body) {
    @Override
    public String toString() {
      return "Answer[" + status + "]";
    }
  }

  private String unreachable(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof java.net.http.HttpTimeoutException)
        return "Keynest didn't answer within " + patience.toSeconds() + " seconds. Nothing was started";
      if (cause instanceof SSLException)
        return "can't trust the certificate of " + route.getHost()
          + ". If it comes from your own certificate authority, set " + CA_FILE;
    }
    return "can't reach " + route.getHost() + ". Nothing was started";
  }

  private static List<Secret> understood(Answer answer) throws RunFailure {
    Object body = null;
    boolean json = false;
    if (answer.body().length <= MAX_BYTES)
      try {
        // This refuses broken text, where new String() would quietly change a secret.
        body = Json.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(answer.body())).toString());
        json = true;
      } catch (Json.Malformed | CharacterCodingException notJson) {
        // Some other server's page; the status says enough.
      }
    String code = body instanceof Map<?, ?> map && map.get("error") instanceof String error ? error : "";
    switch (answer.status()) {
      case 200 -> {
        if (!json)
          throw unexpected();
        return secretsOf(body);
      }
      case 401 -> throw new RunFailure("Keynest doesn't accept this run token. It may have expired or been revoked");
      case 404 -> throw new RunFailure(code.equals("RUN_TOKENS_DISABLED")
        ? "run tokens are turned off on this Keynest server"
        : "this address has no Keynest with run tokens. Check " + URL);
      case 409 -> throw new RunFailure("these variables can't be filled, so nothing was started: " + affected(body)
        + ". Their items may be deleted. Make a new token without them");
      case 429 -> throw new RunFailure("this token or address was used too often"
        + (answer.retryAfter().matches("[0-9]{1,5}") ? ". Try again in " + answer.retryAfter() + " seconds" : ""));
      case 502, 503, 504 -> throw new RunFailure("Keynest can't answer right now. Try again later");
      default -> {
        if (answer.status() / 100 == 3)
          throw new RunFailure(
            "this address leads somewhere else, and keynest doesn't follow. Set " + URL + " to the final address");
        throw new RunFailure("Keynest refused the request (HTTP " + answer.status() + ")");
      }
    }
  }

  private static String affected(Object body) {
    List<String> names = new ArrayList<>();
    if (body instanceof Map<?, ?> map && map.get("variables") instanceof List<?> variables)
      for (Object name : variables)
        if (name instanceof String text && VariableNames.allowed(text))
          names.add(text);
    return names.isEmpty() ? "unknown" : String.join(", ", names);
  }

  /** Checked again before use, so a wrong server can't set a variable that changes how programs start. */
  private static List<Secret> secretsOf(Object body) throws RunFailure {
    if (!(body instanceof Map<?, ?> map) || !(map.get("secrets") instanceof List<?> list) || list.isEmpty()
      || list.size() > MAX_SECRETS)
      throw unexpected();
    List<Secret> secrets = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (Object entry : list) {
      if (!(entry instanceof Map<?, ?> secret) || !(secret.get("name") instanceof String name)
        || !(secret.get("value") instanceof String value))
        throw unexpected();
      if (!VariableNames.allowed(name) || !names.add(name))
        throw new RunFailure("the server sent a variable name that isn't allowed, so nothing was started");
      secrets.add(new Secret(name, value));
    }
    return secrets;
  }

  private static RunFailure unexpected() {
    return new RunFailure("the answer isn't Keynest's. Check " + URL);
  }

  /** The usual authorities and those in the file; every other check stays as it is. */
  private static SSLContext trusting(String file) throws RunFailure {
    try {
      Collection<? extends Certificate> own;
      try (InputStream in = Files.newInputStream(Path.of(file))) {
        own = CertificateFactory.getInstance("X.509").generateCertificates(in);
      }
      if (own.isEmpty())
        throw new RunFailure(CA_FILE + " holds no certificate");
      var usual = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      usual.init((KeyStore) null);
      KeyStore all = KeyStore.getInstance(KeyStore.getDefaultType());
      all.load(null, null);
      int number = 0;
      for (TrustManager manager : usual.getTrustManagers())
        if (manager instanceof X509TrustManager x509)
          for (X509Certificate authority : x509.getAcceptedIssuers())
            all.setCertificateEntry("usual-" + number++, authority);
      for (Certificate authority : own)
        all.setCertificateEntry("own-" + number++, authority);
      var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(all);
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, trust.getTrustManagers(), null);
      return context;
    } catch (IOException | InvalidPathException | GeneralSecurityException unusable) {
      throw new RunFailure("can't use the certificates in " + CA_FILE + ". It must be a PEM file");
    }
  }
}
