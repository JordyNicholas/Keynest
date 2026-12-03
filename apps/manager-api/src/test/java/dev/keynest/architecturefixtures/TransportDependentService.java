package dev.keynest.architecturefixtures;

import dev.keynest.manager.api.RouteAccessCatalog;
import dev.keynest.manager.auth.AuthController;
import dev.keynest.manager.http.ApiPaths;
import org.springframework.stereotype.Service;

/** Deliberately invalid test bytecode; imported explicitly only by negative rule checks. */
@Service
public class TransportDependentService {
  private ApiPaths paths;
  private RouteAccessCatalog catalog;
  private AuthController controller;
}
