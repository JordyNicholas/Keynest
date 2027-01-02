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
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** One request to the owner's Keynest and its answer: never a redirect, never plain http to another machine. */
final class Http {
  static final String URL = "KEYNEST_URL";
  static final String CA_FILE = "KEYNEST_CA_FILE";
  private static final Set<String> SAME_MACHINE = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
  private static final int MAX_BYTES = 4 * 1024 * 1024;
  private static final long HURRY_NANOS = 4_000_000_000L;

  /** No answer came, or none that can be trusted. The server may still have done what it was asked. */
  static final class Unanswered extends Exception {
    private static final long serialVersionUID = 1L;

    private Unanswered(String message) {
      super(message, null, false, false);
    }
  }

  /** {@code body} is what {@link Json} made of it, when it is JSON; else {@code null}. */
  record Answer(int status, String retryAfter, boolean json, Object body) {
    /** The code of a refusal, or an empty text. */
    String error() {
      return body instanceof Map<?, ?> map && map.get("error") instanceof String error ? error : "";
    }

    @Override
    public String toString() {
      return "Answer[" + status + "]";
    }
  }

  private final URI base;
  private final Duration patience;
  private final HttpClient client;
  /** When {@link #hurry} was called; 0 before. */
  private volatile long hurried;

  private Http(URI base, Duration patience, HttpClient client) {
    this.base = base;
    this.patience = patience;
    this.client = client;
  }

  static Http from(Host host, Duration patience) throws RunFailure {
    URI base = base(host.variable(URL));
    var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
      .connectTimeout(patience);
    String caFile = host.variable(CA_FILE);
    if (caFile != null)
      client.sslContext(trusting(caFile));
    return new Http(base, patience, client.build());
  }

  static URI base(String address) throws RunFailure {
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
    return URI.create(base);
  }

  /** The server's name, for messages. */
  String server() {
    return base.getHost();
  }

  /** From now on no request takes longer than a few seconds, one that is under way included. */
  void hurry() {
    if (hurried == 0)
      hurried = System.nanoTime();
  }

  /** Waits for {@code patience}, or less after {@link #hurry}. */
  private Answer waited(Future<Answer> pending) throws TimeoutException, ExecutionException, InterruptedException {
    long asked = System.nanoTime();
    while (true)
      try {
        return pending.get(100, TimeUnit.MILLISECONDS);
      } catch (TimeoutException notYet) {
        long now = System.nanoTime();
        if (now - asked > patience.toNanos() || hurried != 0 && now - Math.max(asked, hurried) > HURRY_NANOS) {
          pending.cancel(true);
          throw notYet;
        }
      }
  }

  /** One try, with {@code patience} for everything. {@code json} may be {@code null}, and so may {@code bearer}. */
  Answer post(String path, String bearer, String json) throws Unanswered {
    var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(patience).header("Accept",
      "application/json");
    if (bearer != null)
      request.header("Authorization", "Bearer " + bearer);
    if (json != null)
      request.header("Content-Type", "application/json");
    request.POST(json == null
      ? HttpRequest.BodyPublishers.noBody()
      : HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
    // The limit holds for a slow body too, which the request's own timeout doesn't cover.
    var pending = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream())
      .thenApplyAsync(answer -> {
        try (InputStream body = answer.body()) {
          return understood(answer.statusCode(), answer.headers().firstValue("Retry-After").orElse(""),
            body.readNBytes(MAX_BYTES + 1));
        } catch (IOException broken) {
          throw new java.io.UncheckedIOException(broken);
        }
      });
    try {
      return waited(pending);
    } catch (TimeoutException slow) {
      throw new Unanswered(slow());
    } catch (ExecutionException failed) {
      throw new Unanswered(unreachable(failed));
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new Unanswered("stopped");
    }
  }

  private static Answer understood(int status, String retryAfter, byte[] bytes) {
    if (bytes.length <= MAX_BYTES)
      try {
        // This refuses broken text, where new String() would quietly change a secret.
        return new Answer(status, retryAfter, true,
          Json.read(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()));
      } catch (Json.Malformed | CharacterCodingException notJson) {
        // Some other server's page; the status says enough.
      }
    return new Answer(status, retryAfter, false, null);
  }

  private String slow() {
    return "Keynest didn't answer within " + patience.toSeconds() + " seconds";
  }

  private String unreachable(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof java.net.http.HttpTimeoutException)
        return slow();
      if (cause instanceof SSLException)
        return "can't trust the certificate of " + server() + ". If it comes from your own certificate authority, set "
          + CA_FILE;
    }
    return "can't reach " + server();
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
