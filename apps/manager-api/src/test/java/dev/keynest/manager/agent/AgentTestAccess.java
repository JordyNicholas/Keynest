package dev.keynest.manager.agent;

import org.springframework.context.ApplicationContext;

/** Lets HTTP tests run the clean-up job at a moment they choose. */
public final class AgentTestAccess {
  private AgentTestAccess() {
  }

  public static void sweep(ApplicationContext context) {
    context.getBean(AgentConnectionMaintenance.class).sweep();
  }

  /** What a start of the application does before it accepts requests. */
  public static void start(ApplicationContext context) throws Exception {
    context.getBean(AgentConnectionStartup.class).afterPropertiesSet();
  }
}
