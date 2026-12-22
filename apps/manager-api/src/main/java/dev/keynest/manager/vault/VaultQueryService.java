package dev.keynest.manager.vault;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@Service
public class VaultQueryService {
  private final VaultMetadataQueries queries;
  private final AccountPasswordPolicyService policies;
  private final Clock clock;
  private final VaultAnchor anchor;

  public VaultQueryService(VaultMetadataQueries queries, AccountPasswordPolicyService policies, Clock clock,
    VaultAnchor anchor) {
    this.queries = queries;
    this.anchor = anchor;
    this.policies = policies;
    this.clock = clock;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Overview overview(UserAccount owner) {
    Instant asOf = clock.instant();
    UUID user = owner.getId();
    var next = summaries(user, queries.summaries(user, asOf, "next"));
    return new Overview(asOf, queries.counts(user, asOf), next.isEmpty() ? null : next.getFirst(),
      summaries(user, queries.summaries(user, asOf, "attention")),
      summaries(user, queries.summaries(user, asOf, "recent")), policies.inspect(owner), missing(user));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public SearchPage search(UserAccount owner, SearchRequest body) {
    VaultSearch search = VaultSearch.of(body);
    Instant asOf = clock.instant();
    // ADR-0035 §4: every matching row is opened to search and order it; only one page is returned.
    List<VaultMetadataQueries.Listed> matching = queries.matching(owner.getId(), search, asOf);
    long count = matching.size();
    int pages = (int) Math.min(Integer.MAX_VALUE, (count + search.size() - 1) / search.size());
    int page = Math.min(search.page(), Math.max(0, pages - 1));
    int from = (int) Math.min(count, (long) page * search.size());
    List<VaultMetadataQueries.Listed> rows = matching.subList(from, (int) Math.min(count, from + search.size()));
    Map<UUID, VaultAnchor.Mismatch> mismatched = anchor.checkListed(owner.getId(),
      rows.stream().map(VaultMetadataQueries.Listed::row).toList());
    List<VaultMetadata> items = new ArrayList<>();
    var deletedLogins = queries.deletedIds(owner.getId());
    for (VaultMetadataQueries.Listed row : rows)
      items.add(mismatched.containsKey(row.row().id())
        ? VaultMetadata.unavailable(row.row().id())
        : VaultMetadata.of(row, deletedLogins));
    return new SearchPage(asOf, items, count, page, search.size(), pages, queries.counts(owner.getId(), asOf),
      missing(owner.getId()));
  }

  /** ADR-0025: rows that differ from the anchor show only their ID, marked unavailable. */
  private List<VaultMetadata.Summary> summaries(UUID user, Collection<VaultMetadataQueries.Listed> rows) {
    Map<UUID, VaultAnchor.Mismatch> mismatched = anchor.checkListed(user,
      rows.stream().map(VaultMetadataQueries.Listed::row).toList());
    return rows.stream()
      .map(row -> mismatched.containsKey(row.row().id())
        ? VaultMetadata.Summary.unavailable(row.row().id())
        : VaultMetadata.Summary.of(row))
      .toList();
  }

  /** ADR-0025: anchored items whose rows are gone; never hidden, so lists show their count. */
  private long missing(UUID user) {
    if (!anchor.enabled())
      return 0;
    // ADR-0036 §5: a row in Recently deleted that differs from the anchor may have had its deletion date written behind
    // the anchor, so it counts as unavailable here too rather than hiding.
    List<VaultMetadataQueries.Listed> deleted = queries.deleted(user);
    long tampered = anchor.checkListed(user, deleted.stream().map(VaultMetadataQueries.Listed::row).toList()).size();
    return anchor.missing(user, queries.ids(user)).size() + tampered;
  }

  /** {@code missingItems}: items the rollback anchor holds whose rows are gone (ADR-0025). */
  public record Overview(Instant asOf, VaultMetadata.Counts counts, VaultMetadata.Summary nextExpiry,
    List<VaultMetadata.Summary> attention, List<VaultMetadata.Summary> recent, AccountPasswordPolicyService.View policy,
    long missingItems) {
  }
  /** {@code missingItems}: items the rollback anchor holds whose rows are gone (ADR-0025). */
  public record SearchPage(Instant asOf, List<VaultMetadata> items, long totalMatches, int page, int size,
    int totalPages, VaultMetadata.Counts counts, long missingItems) {
  }
  public record SearchRequest(@Min(0) @Max(100000) Integer page, Integer size, @Size(max = 200) String query,
    @Size(max = 16) String field, @Size(max = 16) String expiry, @Size(max = 16) String sort, UUID itemId,
    @Size(max = 32) String kind) {
    public SearchRequest(Integer page, Integer size, String query, String field, String expiry, String sort,
      UUID itemId) {
      this(page, size, query, field, expiry, sort, itemId, null);
    }
  }
}
