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
import java.util.regex.Pattern;

/**
 * The one way an AI adapter reaches its provider (ADR-0010, ADR-0019): HTTP/1.1, no redirects, no proxy whatever the
 * JVM settings, a 3-second connection limit, a total limit of at most 15 seconds, no retries, no compressed answers
 * and a 32 KiB answer limit. The answer bytes are zeroed once the adapter has read them, and every failure becomes a
 * fixed {@link AiFailure} code with no provider text.
 */
final class AiTransport implements AutoCloseable {
  static final int MAX_ANSWER_BYTES = 32768;
  private static final Pattern MODEL = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");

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

  private final HttpClient client;
  private final Duration timeout;

  AiTransport(Duration timeout) {
    if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(15)) > 0) {
      throw new IllegalArgumentException("AI transport timeout exceeds its bound");
    }
    this.timeout = timeout;
    this.client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3))
      .followRedirects(HttpClient.Redirect.NEVER).proxy(new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
          return List.of(Proxy.NO_PROXY);
        }
        @Override
        public void connectFailed(URI uri, SocketAddress address, java.io.IOException failure) {
        }
      }).build();
  }

  /** A reviewed model name: letters, digits, dot, dash and underscore only, so it can never change an address. */
  static boolean validModel(String model) {
    return model != null && MODEL.matcher(model).matches();
  }

  /** Whether {@code endpoint} is the fixed destination or a loopback test address with exactly {@code path}. */
  static boolean allowedDestination(URI endpoint, URI fixed, String path) {
    return fixed.equals(endpoint) || "http".equals(endpoint.getScheme()) && "127.0.0.1".equals(endpoint.getHost())
      && path.equals(endpoint.getPath()) && endpoint.getUserInfo() == null && endpoint.getQuery() == null
      && endpoint.getFragment() == null;
  }

  <T> T post(URI endpoint, Map<String, String> headers, byte[] body, Reader<T> reader) {
    CompletableFuture<HttpResponse<byte[]>> pending = null;
    byte[] bytes = null;
    try {
      var builder = HttpRequest.newBuilder(endpoint).timeout(timeout).header("Content-Type", "application/json")
        .header("Accept", "application/json").header("Accept-Encoding", "identity");
      headers.forEach(builder::header);
      pending = client.sendAsync(builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
        info -> new LimitedBody());
      HttpResponse<byte[]> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      bytes = response.body();
      boolean compressed = !response.headers().firstValue("Content-Encoding").orElse("identity")
        .equalsIgnoreCase("identity");
      return reader.read(new Answer(response.statusCode(), compressed, bytes));
    } catch (AiFailure failure) {
      throw failure;
    } catch (TimeoutException failure) {
      throw new AiFailure(AiFailure.Code.AI_TIMEOUT);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } catch (ExecutionException failure) {
      Throwable cause = failure.getCause();
      for (int depth = 0; cause != null && depth < 8; depth++, cause = cause.getCause()) {
        if (cause instanceof AiFailure bounded)
          throw bounded;
        if (cause instanceof java.net.http.HttpTimeoutException)
          throw new AiFailure(AiFailure.Code.AI_TIMEOUT);
      }
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } catch (Exception ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    } finally {
      if (pending != null && !pending.isDone())
        pending.cancel(true);
      if (bytes != null)
        Arrays.fill(bytes, (byte) 0);
    }
  }

  @Override
  public void close() {
    client.close();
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
