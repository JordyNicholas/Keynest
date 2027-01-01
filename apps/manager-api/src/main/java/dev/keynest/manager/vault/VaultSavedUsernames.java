package dev.keynest.manager.vault;

import dev.keynest.manager.ai.SavedUsernames;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-0045 §3: the usernames to take out of a pasted breach notice, read from the items' details alone; no password is
 * opened. An item that differs from the rollback anchor still gives its username here, because taking out one too many
 * harms nobody.
 */
@Component
class VaultSavedUsernames implements SavedUsernames {
  private final VaultMetadataQueries queries;
  private final UserAccountRepository accounts;

  VaultSavedUsernames(VaultMetadataQueries queries, UserAccountRepository accounts) {
    this.queries = queries;
    this.accounts = accounts;
  }

  @Override
  @Transactional(readOnly = true)
  public Names of(UUID owner) {
    List<VaultMetadataQueries.Listed> rows = new ArrayList<>(queries.all(owner));
    rows.addAll(queries.deleted(owner));
    List<String> names = new ArrayList<>();
    int unread = 0;
    for (VaultMetadataQueries.Listed row : rows) {
      if (row.metadata() == null)
        unread++;
      else if (row.metadata().username() != null)
        names.add(row.metadata().username());
    }
    accounts.findById(owner).map(UserAccount::getEmail).ifPresent(names::add);
    return new Names(names, unread);
  }
}
