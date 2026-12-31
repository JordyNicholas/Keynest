package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiProperties;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ADR-0042 §4: the operator's own servers, up to {@value AiProperties#OWN_SERVERS}. One that is set up wrongly, or that
 * repeats an earlier one's address and model, isn't offered; the log then names the setting and never its value, and
 * Keynest still starts.
 */
@Configuration
public class OwnServers {
  private static final Logger LOG = LoggerFactory.getLogger(OwnServers.class);

  /** The servers by place; a place with nothing usable holds null. */
  static List<OwnServer> read(AiProperties properties) {
    var servers = new OwnServer[AiProperties.OWN_SERVERS];
    if (!properties.isEnabled())
      return Arrays.asList(servers);
    Set<String> seen = new HashSet<>();
    for (int place = 0; place < servers.length; place++) {
      AiProperties.OwnServerSettings settings = properties.ownServer(place);
      if (settings.empty())
        continue;
      try {
        OwnServer server = OwnServer.read(place, settings);
        if (seen.add(server.identity()))
          servers[place] = server;
        else
          LOG.warn("KEYNEST_AI_CUSTOM_{} has the same address and model as an earlier server, so it is not offered",
            place);
      } catch (OwnServer.Wrong wrong) {
        LOG.warn("KEYNEST_AI_CUSTOM_{}_{} is missing or not allowed, so that server is not offered", place,
          wrong.getMessage());
      }
    }
    return Arrays.asList(servers);
  }

  /** The servers as read at the start, so that each is checked and logged once. */
  record Read(List<OwnServer> byPlace) {
    AiProvider provider(int place) {
      return new OwnServerProvider(place, byPlace.get(place));
    }
  }

  @Bean
  Read ownServersRead(AiProperties properties) {
    return new Read(read(properties));
  }

  @Bean
  AiProvider ownServer0AiProvider(Read servers) {
    return servers.provider(0);
  }

  @Bean
  AiProvider ownServer1AiProvider(Read servers) {
    return servers.provider(1);
  }

  @Bean
  AiProvider ownServer2AiProvider(Read servers) {
    return servers.provider(2);
  }

  @Bean
  AiProvider ownServer3AiProvider(Read servers) {
    return servers.provider(3);
  }

  @Bean
  AiProvider ownServer4AiProvider(Read servers) {
    return servers.provider(4);
  }
}
