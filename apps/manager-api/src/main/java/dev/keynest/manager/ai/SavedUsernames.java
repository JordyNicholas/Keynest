package dev.keynest.manager.ai;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * ADR-0045 §3: the usernames to take out of a pasted breach notice. The Vault answers it, so the AI features still can't
 * reach into the Vault. The names are only ever compared with the owner's own pasted text inside Keynest: they go to no
 * provider, no answer and no log.
 */
public interface SavedUsernames {
  Names of(UUID owner);

  /**
   * @param names  every saved username, those in Recently deleted included, and the address the owner signs in with
   * @param unread how many items have details Keynest can't open, so their usernames can't be looked for
   */
  record Names(Collection<String> names, int unread) {
    public Names {
      names = List.copyOf(names);
    }

    @Override
    public String toString() {
      return "Names[redacted]";
    }
  }
}
