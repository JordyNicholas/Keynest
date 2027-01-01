/** {@code keynest run} (ADR-0043 §7), with nothing but the JDK's own library. */
module dev.keynest.cli {
  requires java.net.http;
  // Telling SIGTERM and SIGINT apart: Java's supported interface can't.
  requires jdk.unsupported;
}
