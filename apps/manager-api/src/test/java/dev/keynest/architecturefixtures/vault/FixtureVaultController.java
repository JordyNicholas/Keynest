package dev.keynest.architecturefixtures.vault;

import dev.keynest.architecturefixtures.api.FixtureRoutes;
import org.springframework.web.bind.annotation.RestController;

/** Test-only controller that may use the edge; its cycle with the edge is ignored by design. */
@RestController
public class FixtureVaultController {
  private FixtureRoutes routes;
}
