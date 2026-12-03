package dev.keynest.architecturefixtures.vault;

import dev.keynest.architecturefixtures.http.FixtureHttpPaths;
import org.springframework.web.bind.annotation.RestController;

/** Test-only controller that uses HTTP primitives, as feature controllers may. */
@RestController
public class FixtureVaultController {
  private final String route = FixtureHttpPaths.route();
}
