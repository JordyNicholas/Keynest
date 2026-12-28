package dev.keynest.manager.ai;

/**
 * ADR-0010 and ADR-0039 §7: what the last provider call on this request thread came to, as two fixed numbers for the
 * security event: the provider's HTTP status, or {@code 0} when no answer came back, and how many attempts were made.
 * Never anything the provider wrote. A controller starts it before calling the service and finishes it afterwards.
 */
public final class AiCallTrace {
  /** What one request's provider call came to. */
  public record Call(int providerStatus, int attempts) {
  }

  private static final ThreadLocal<int[]> CURRENT = new ThreadLocal<>();

  private AiCallTrace() {
  }

  /** Starts recording for this request thread; a call that never reaches the provider records nothing. */
  public static void start() {
    CURRENT.set(new int[]{-1, 0});
  }

  /** Called by the transport after each attempt, with the HTTP status or {@code 0} for no answer. */
  static void attempt(int providerStatus) {
    int[] call = CURRENT.get();
    if (call != null) {
      call[0] = providerStatus < 100 || providerStatus > 599 ? 0 : providerStatus;
      call[1]++;
    }
  }

  /** Stops recording and answers what was recorded, or {@code null} when no attempt was made. */
  public static Call finish() {
    int[] call = CURRENT.get();
    CURRENT.remove();
    return call == null || call[1] == 0 ? null : new Call(call[0], call[1]);
  }
}
