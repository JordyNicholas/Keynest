package dev.keynest.manager.ai;

import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.net.ssl.SSLParameters;

/**
 * The one way an AI adapter reaches its provider (ADR-0010, ADR-0019): HTTP/1.1, no redirects, no proxy whatever the
 * JVM settings, a 3-second connection limit, a total limit of at most 15 seconds for every attempt together (60 for
 * the operator's own servers, ADR-0042 §4), at most
 * one more attempt when the provider said it didn't handle the request or couldn't be reached (ADR-0039 §7) and didn't
 * say not to (ADR-0042 §7), no compressed answers and a 32 KiB answer limit. The answer bytes are zeroed once the
 * adapter has read them, and every failure becomes a fixed {@link AiFailure} code with no provider text.
 */
final class AiTransport implements AutoCloseable {
  static final int MAX_ANSWER_BYTES = 32768;
  /** What an answer may cost where thinking is off or at the setting the model's family is known to need. */
  static final int OUTPUT_TOKENS = 512;
  /** Room for a model that always thinks or that Keynest doesn't know: thinking counts too (ADR-0042 §7). */
  static final int OUTPUT_TOKENS_WITH_THINKING = 2048;
  /** At most one more attempt, only when the provider said it didn't handle the request (ADR-0039 §7). */
  static final int MAX_ATTEMPTS = 2;
  /** Unavailable or overloaded. 529 is Anthropic's "temporarily overloaded" (ADR-0042 §7). */
  static final java.util.Set<Integer> RETRY_STATUSES = java.util.Set.of(502, 503, 529);
  static final Duration RETRY_WAIT = Duration.ofSeconds(1);
  static final Duration RETRY_MIN_LEFT = Duration.ofSeconds(5);
  private static final Pattern MODEL = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
  private static final Pattern BODY_MODEL = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}");

  /** One answer as received; {@code body} is zeroed after the reader returns. */
  record Answer(int status, boolean compressed, byte[] body) {
    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  @FunctionalInterface
  interface Reader<T> {
    T read(Answer answer);
  }

  private final Duration timeout;
  /** Made for the first request, so a provider that isn't offered costs no thread. */
  private HttpClient client;
  private boolean closed;

  AiTransport(Duration timeout) {
    this(timeout, Duration.ofSeconds(15));
  }

  /** For a server the operator added, which may have to load its model first (ADR-0042 §4). */
  static AiTransport forOwnServer(Duration timeout) {
    return new AiTransport(timeout, Duration.ofSeconds(60));
  }

  private AiTransport(Duration timeout, Duration bound) {
    if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(bound) > 0) {
      throw new IllegalArgumentException("AI transport timeout exceeds its bound");
    }
    this.timeout = timeout;
  }

  /** Asks for the server's name to match its certificate here, so that no JVM option can leave that check out. */
  private static SSLParameters nameChecked() {
    var parameters = new SSLParameters();
    parameters.setEndpointIdentificationAlgorithm("HTTPS");
    return parameters;
  }

  // Package-private so that a test can read its settings.
  synchronized HttpClient client() {
    if (closed)
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    if (client == null)
      client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
        .sslParameters(nameChecked()).followRedirects(HttpClient.Redirect.NEVER).proxy(new ProxySelector() {
          @Override
          public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
          }
          @Override
          public void connectFailed(URI uri, SocketAddress address, java.io.IOException failure) {
          }
        }).build();
    return client;
  }

  /** A reviewed model name: letters, digits, dot, dash and underscore only, so it can never change an address. */
  static boolean validModel(String model) {
    return model != null && MODEL.matcher(model).matches();
  }

  /** The same for a provider whose model name goes only in the request's body, so {@code /} and {@code :} are safe. */
  static boolean validBodyModel(String model) {
    return model != null && BODY_MODEL.matcher(model).matches();
  }

  /** The same server's address with another path: the fixed host, or a loopback test address. */
  static URI sibling(URI endpoint, String path) {
    return endpoint.resolve(path);
  }

  /** Whether {@code endpoint} is the fixed destination or a loopback test address with exactly {@code path}. */
  static boolean allowedDestination(URI endpoint, URI fixed, String path) {
    return fixed.equals(endpoint) || "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
      && path.equals(endpoint.getPath()) && endpoint.getUserInfo() == null && endpoint.getQuery() == null
      && endpoint.getFragment() == null;
  }

  /** One read-only request with no body, never sent again (ADR-0041 §4). */
  <T> T get(URI endpoint, Map<String, String> headers, Reader<T> reader) {
    return once(endpoint, headers, null, reader, System.nanoTime() + timeout.toNanos(), false,
      info -> new LimitedBody());
  }

  /** The same, for an address that answers with a long list: only the status is read, and the answer is dropped. */
  int status(URI endpoint, Map<String, String> headers) {
    return once(endpoint, headers, null, Answer::status, System.nanoTime() + timeout.toNanos(), false,
      info -> new DroppedBody());
  }

  /** What a status says about a key where only 401 means that the key itself is wrong (ADR-0041 §4). */
  static AiProvider.KeyCheck keyCheck(int status) {
    return switch (status) {
      case 200 -> AiProvider.KeyCheck.ACCEPTED;
      case 401 -> AiProvider.KeyCheck.REFUSED;
      default -> AiProvider.KeyCheck.UNKNOWN;
    };
  }

  /**
   * One request, with at most one more attempt (ADR-0039 §7) when the provider answered 502, 503 or 529, which
   * say it didn't handle the request (unavailable or overloaded), or the connection couldn't be made. An answer with
   * {@code x-should-retry: false} is final. Both attempts share one total limit; the second waits a second first and
   * starts only if at least five seconds are left. A slow or lost answer is never sent again, because the provider may
   * have run it.
   */
  <T> T post(URI endpoint, Map<String, String> headers, byte[] body, Reader<T> reader) {
    return post(() -> endpoint, headers, body, reader);
  }

  /** The same, asking {@code destination} where to go before each attempt, so a checked address is never an old one. */
  <T> T post(Supplier<URI> destination, Map<String, String> headers, byte[] body, Reader<T> reader) {
    long deadline = System.nanoTime() + timeout.toNanos();
    for (int attempt = 1;; attempt++) {
      try {
        return once(destination.get(), headers, body, reader, deadline, attempt < MAX_ATTEMPTS,
          info -> new LimitedBody());
      } catch (NoAnswer retry) {
        long left = deadline - System.nanoTime();
        if (attempt >= MAX_ATTEMPTS || left < RETRY_WAIT.plus(RETRY_MIN_LEFT).toNanos())
          throw new AiFailure(retry.code);
        try {
          Thread.sleep(RETRY_WAIT.toMillis());
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
        }
      }
    }
  }

  /** The provider gave no answer it can have run; the code is what to report if no attempt is left. */
  private static final class NoAnswer extends RuntimeException {
    private final AiFailure.Code code;
    NoAnswer(AiFailure.Code code) {
      super(code.name(), null, false, false);
      this.code = code;
    }
  }

  private <T> T once(URI endpoint, Map<String, String> headers, byte[] body, Reader<T> reader, long deadline,
    boolean mayRetry, HttpResponse.BodyHandler<byte[]> handler) {
    CompletableFuture<HttpResponse<byte[]>> pending = null;
    byte[] bytes = null;
    boolean answered = false;
    try {
      Duration left = Duration.ofNanos(Math.max(deadline - System.nanoTime(), 1_000_000L));
      var builder = HttpRequest.newBuilder(endpoint).timeout(left).header("Accept", "application/json")
        .header("Accept-Encoding", "identity");
      headers.forEach(builder::header);
      if (body == null)
        builder.GET();
      else
        builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
      pending = client().sendAsync(builder.build(), handler);
      HttpResponse<byte[]> response = pending.get(left.toMillis(), TimeUnit.MILLISECONDS);
      bytes = response.body();
      answered = true;
      AiCallTrace.attempt(response.statusCode());
      if (mayRetry && RETRY_STATUSES.contains(response.statusCode()) && !saysNotToRetry(response))
        throw new NoAnswer(AiFailure.Code.AI_UNAVAILABLE);
      boolean compressed = !response.headers().firstValue("Content-Encoding").orElse("identity")
        .equalsIgnoreCase("identity");
      return reader.read(new Answer(response.statusCode(), compressed, bytes));
    } catch (AiFailure | NoAnswer failure) {
      throw failure;
    } catch (TimeoutException failure) {
      AiCallTrace.attempt(0);
      throw new AiFailure(AiFailure.Code.AI_TIMEOUT);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } catch (ExecutionException failure) {
      if (!answered)
        AiCallTrace.attempt(0);
      Throwable cause = failure.getCause();
      for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
        if (cause instanceof AiFailure bounded)
          throw bounded;
        if (cause instanceof java.net.http.HttpConnectTimeoutException)
          throw mayRetry ? new NoAnswer(AiFailure.Code.AI_TIMEOUT) : new AiFailure(AiFailure.Code.AI_TIMEOUT);
        if (cause instanceof java.net.http.HttpTimeoutException)
          throw new AiFailure(AiFailure.Code.AI_TIMEOUT);
        if (cause instanceof java.net.ConnectException)
          throw mayRetry ? new NoAnswer(AiFailure.Code.AI_UNAVAILABLE) : new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
      }
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } catch (Exception ignored) {
      if (!answered)
        AiCallTrace.attempt(0);
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } finally {
      if (pending != null && !pending.isDone())
        pending.cancel(true);
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
    }
  }

  /** OpenAI and Anthropic send this header; any one of its values saying no is enough. */
  private static boolean saysNotToRetry(HttpResponse<?> response) {
    return response.headers().allValues("x-should-retry").stream()
      .anyMatch(value -> value.strip().equalsIgnoreCase("false"));
  }

  @Override
  public void close() {
    HttpClient made;
    synchronized (this) {
      closed = true;
      made = client;
    }
    // Outside the lock: this waits for running requests, and nobody else should wait with it.
    if (made != null)
      made.close();
  }

  /** Reads nothing of the answer: the connection is given up as soon as the status is known. */
  private static final class DroppedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final CompletableFuture<byte[]> body = new CompletableFuture<>();
    @Override
    public CompletionStage<byte[]> getBody() {
      return body.minimalCompletionStage();
    }
    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      body.complete(new byte[0]);
      subscription.cancel();
    }
    @Override
    public void onNext(List<ByteBuffer> buffers) {
    }
    @Override
    public void onError(Throwable failure) {
      body.completeExceptionally(failure);
    }
    @Override
    public void onComplete() {
      body.complete(new byte[0]);
    }
  }

  private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
    private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
    private Flow.Subscription subscription;
    private int size;
    private boolean stopped;
    @Override
    public CompletionStage<byte[]> getBody() {
      return delegate.getBody();
    }
    @Override
    public void onSubscribe(Flow.Subscription value) {
      subscription = value;
      delegate.onSubscribe(value);
    }
    @Override
    public void onNext(List<ByteBuffer> buffers) {
      if (stopped)
        return;
      for (ByteBuffer buffer : buffers) {
        if (buffer.remaining() > MAX_ANSWER_BYTES - size) {
          stopped = true;
          subscription.cancel();
          delegate.onError(new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT));
          return;
        }
        size += buffer.remaining();
      }
      delegate.onNext(buffers);
    }
    @Override
    public void onError(Throwable failure) {
      if (!stopped)
        delegate.onError(failure);
    }
    @Override
    public void onComplete() {
      if (!stopped)
        delegate.onComplete();
    }
  }
}
