package dev.keynest.manager.auth.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** Runtime-only localhost test key; no trust-all switch, committed key or provider connection. */
final class EphemeralMailTls {
  static SSLContext create(Path directory) throws Exception {
    String password = UUID.randomUUID().toString();
    Path keys = directory.resolve("disposable.p12");
    Path tool = Path.of(System.getProperty("java.home"), "bin", "keytool");
    Process process = new ProcessBuilder(tool.toString(), "-genkeypair", "-alias", "smtp", "-keyalg", "RSA", "-keysize",
      "2048", "-validity", "2", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-storetype", "PKCS12",
      "-keystore", keys.toString(), "-storepass", password, "-noprompt").redirectOutput(ProcessBuilder.Redirect.DISCARD)
      .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try {
      if (!process.waitFor(30, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IllegalStateException("Fixture certificate generation timed out");
      }
      if (process.exitValue() != 0)
        throw new IllegalStateException("Fixture certificate generation failed");
      KeyStore store = KeyStore.getInstance("PKCS12");
      try (var input = Files.newInputStream(keys)) {
        store.load(input, password.toCharArray());
      }
      var keysFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      keysFactory.init(store, password.toCharArray());
      var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(store);
      var context = SSLContext.getInstance("TLS");
      context.init(keysFactory.getKeyManagers(), trust.getTrustManagers(), null);
      return context;
    } finally {
      Files.deleteIfExists(keys);
    }
  }
}
