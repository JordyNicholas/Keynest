package dev.keynest.manager.testing;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Restores an H2 script backup under a running test instance. Operators restore with the API stopped; a test that keeps
 * its in-memory database alive through a running instance puts the installation claim back as it was (ADR-0027 §8), so
 * the running instance does not see another claim and exit.
 */
public final class RestoreWhileRunning {
  private RestoreWhileRunning() {
  }

  public static void restore(JdbcTemplate jdbc, Path backup) {
    List<Map<String, Object>> claim = jdbc
      .queryForList("SELECT holder, generation, claim_until FROM installation_claim");
    Map<String, Object> fence = jdbc.queryForMap("SELECT holder, generation FROM installation_fence");
    jdbc.execute("DROP ALL OBJECTS");
    jdbc.execute("RUNSCRIPT FROM '" + backup + "'");
    Map<String, Object> row = claim.getFirst();
    jdbc.update("UPDATE installation_claim SET holder = ?, generation = ?, claim_until = ?", row.get("HOLDER"),
      row.get("GENERATION"), row.get("CLAIM_UNTIL"));
    jdbc.update("UPDATE installation_fence SET holder = ?, generation = ?", fence.get("HOLDER"),
      fence.get("GENERATION"));
  }
}
