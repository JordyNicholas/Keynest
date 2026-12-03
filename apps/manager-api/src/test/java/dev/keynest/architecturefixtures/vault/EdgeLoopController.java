package dev.keynest.architecturefixtures.vault;

import dev.keynest.architecturefixtures.api.FixtureRoutes;
import org.springframework.web.bind.annotation.RestController;

/** Deliberately invalid test bytecode: a controller that reaches back into the HTTP edge, closing a cycle. */
@RestController
public class EdgeLoopController {
  private FixtureRoutes routes;
}
