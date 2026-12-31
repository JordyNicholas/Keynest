package dev.keynest.manager.ai;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Test access to an admission whose every call falls in a fresh minute, so no case meets the per-minute budget. */
public final class UnlimitedAiAdmission {
  private UnlimitedAiAdmission() {
  }

  public static AiAdmission create() {
    return new AiAdmission(new Clock() {
      private long minute;
      @Override
      public ZoneId getZone() {
        return ZoneOffset.UTC;
      }
      @Override
      public Clock withZone(ZoneId zone) {
        return this;
      }
      @Override
      public Instant instant() {
        return Instant.ofEpochSecond(60 * minute++);
      }
    });
  }
}
