package dev.keynest.manager.vault;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.springframework.stereotype.Repository;

import java.text.CollationKey;
import java.text.Collator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Bounded read model. No query selects a VaultItem entity or envelope_bytes. Item rows come back with what the rollback
 * anchor's details digest covers and the generation (ADR-0025), so the caller can check them without the envelope.
 *
 * <p>
 * ADR-0035 §4: an item's label, URL and username are sealed, so the kind, expiry and item filters run in SQL first, and
 * the text search and the order by label run in memory on the opened details. Nothing opened is cached or stored.
 */
@Repository
public class VaultMetadataQueries {
  private final EntityManager em;
  private final VaultMetadataSeal seal;

  public VaultMetadataQueries(EntityManager em, VaultMetadataSeal seal) {
    this.em = em;
    this.seal = seal;
  }

  VaultMetadata.Counts counts(UUID owner, Instant asOf) {
    var cb = em.getCriteriaBuilder();
    var query = cb.createTupleQuery();
    var item = query.from(VaultItem.class);
    query.multiselect(cb.count(item), bucketCount(cb, expiry(cb, item, VaultSearch.Expiry.EXPIRED, asOf)),
      bucketCount(cb, expiry(cb, item, VaultSearch.Expiry.SOON, asOf)),
      bucketCount(cb, expiry(cb, item, VaultSearch.Expiry.UPCOMING, asOf)),
      bucketCount(cb, expiry(cb, item, VaultSearch.Expiry.LATER, asOf)),
      bucketCount(cb, expiry(cb, item, VaultSearch.Expiry.UNSET, asOf)));
    query.where(cb.equal(item.get("userId"), owner), inVault(cb, item));
    Tuple values = em.createQuery(query).getSingleResult();
    return new VaultMetadata.Counts(values.get(0, Long.class), values.get(1, Long.class), values.get(2, Long.class),
      values.get(3, Long.class), values.get(4, Long.class), values.get(5, Long.class));
  }

  /**
   * A listed row and its opened details. The anchor checks {@code row}, which holds the stored columns; {@code metadata}
   * is {@code null} when the details cannot be read (ADR-0035). The kind, the count and the For link are plain.
   */
  record Listed(VaultAnchorRow row, VaultItemMetadata metadata) {
    String kind() {
      return row.kind();
    }

    Integer codesLeft() {
      return row.codesLeft();
    }

    UUID forItem() {
      return row.forItem();
    }

    @Override
    public String toString() {
      return "Listed[redacted]";
    }
  }

  /**
   * Every row of the owner that matches {@code search}, in the list's order: by label, or by expiry and then label,
   * and then by ID. Rows whose details cannot be read match no text and come last among equals.
   */
  List<Listed> matching(UUID owner, VaultSearch search, Instant asOf) {
    var cb = em.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = cb.createTupleQuery();
    var item = query.from(VaultItem.class);
    query.multiselect(listed(item));
    query.where(filters(cb, item, owner, search, asOf));
    List<Listed> rows = new ArrayList<>();
    for (Tuple values : em.createQuery(query).getResultList()) {
      Listed row = row(owner, values);
      if (matchesText(row.metadata(), search))
        rows.add(row);
    }
    rows.sort(order(search.order()));
    return rows;
  }

  List<Listed> summaries(UUID owner, Instant asOf, String kind) {
    var cb = em.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = cb.createTupleQuery();
    var item = query.from(VaultItem.class);
    query.multiselect(listed(item));
    var predicates = new ArrayList<Predicate>();
    predicates.add(cb.equal(item.get("userId"), owner));
    predicates.add(inVault(cb, item));
    if ("attention".equals(kind))
      predicates.add(expiry(cb, item, VaultSearch.Expiry.ATTENTION, asOf));
    if ("next".equals(kind))
      predicates.add(cb.greaterThan(item.get("expiresAt"), asOf));
    query.where(predicates.toArray(Predicate[]::new));
    query.orderBy("recent".equals(kind) ? cb.desc(item.get("updatedAt")) : cb.asc(item.get("expiresAt")),
      cb.asc(item.get("id")));
    return em.createQuery(query).setMaxResults("next".equals(kind) ? 1 : 5).getResultList().stream()
      .map(row -> row(owner, row)).toList();
  }

  /** Every row of the owner with its opened details, in no particular order (ADR-0035 §4: the restore comparison). */
  List<Listed> all(UUID owner) {
    return all(owner, null);
  }

  /**
   * Every row of the owner of one kind ({@code null} for every kind) with its opened details, in no particular order
   * (ADR-0035 §4: the duplicate check). The rows are not loaded as entities, so a row the anchor refuses blocks nothing
   * until it is loaded.
   */
  List<Listed> all(UUID owner, String kind) {
    var cb = em.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = cb.createTupleQuery();
    var item = query.from(VaultItem.class);
    query.multiselect(listed(item));
    query.where(kind == null
      ? cb.and(cb.equal(item.get("userId"), owner), inVault(cb, item))
      : cb.and(cb.equal(item.get("userId"), owner), inVault(cb, item), cb.equal(item.get("kind"), kind)));
    return em.createQuery(query).getResultList().stream().map(row -> row(owner, row)).toList();
  }

  /**
   * ADR-0036 §3: the owner's items in Recently deleted with their opened details, the most recently deleted first, then
   * by ID.
   */
  List<Listed> deleted(UUID owner) {
    var cb = em.getCriteriaBuilder();
    CriteriaQuery<Tuple> query = cb.createTupleQuery();
    var item = query.from(VaultItem.class);
    query.multiselect(listed(item));
    query.where(cb.equal(item.get("userId"), owner), cb.isNotNull(item.get("deletedAt")));
    query.orderBy(cb.desc(item.get("deletedAt")), cb.asc(item.get("id")));
    return em.createQuery(query).getResultList().stream().map(row -> row(owner, row)).toList();
  }

  /** ADR-0036 §2: the IDs of the owner's items in Recently deleted. */
  java.util.Set<UUID> deletedIds(UUID owner) {
    var cb = em.getCriteriaBuilder();
    var query = cb.createQuery(UUID.class);
    var item = query.from(VaultItem.class);
    query.select(item.get("id")).where(cb.equal(item.get("userId"), owner), cb.isNotNull(item.get("deletedAt")));
    return java.util.Set.copyOf(em.createQuery(query).getResultList());
  }

  /** ADR-0036 §2: an item in Recently deleted is absent from every list, count and check of the Vault. */
  private static Predicate inVault(CriteriaBuilder cb, Root<VaultItem> item) {
    return cb.isNull(item.get("deletedAt"));
  }

  /**
   * Every item ID of the owner, items in Recently deleted included, to find anchored items whose rows are gone
   * (ADR-0036 §2).
   */
  List<UUID> ids(UUID owner) {
    var cb = em.getCriteriaBuilder();
    var query = cb.createQuery(UUID.class);
    var item = query.from(VaultItem.class);
    query.select(item.get("id")).where(cb.equal(item.get("userId"), owner));
    return em.createQuery(query).getResultList();
  }

  private static List<jakarta.persistence.criteria.Selection<?>> listed(Root<VaultItem> item) {
    return List.of(item.get("id"), item.get("generation"), item.get("label"), item.get("username"), item.get("url"),
      item.get("policyId"), item.get("expiresAt"), item.get("lastRotatedAt"), item.get("notifyBeforeDays"),
      item.get("aadVersion"), item.get("createdAt"), item.get("updatedAt"), item.get("kind"), item.get("codesLeft"),
      item.get("forItem"), item.get("metadataEnvelope"), item.get("itemRules"), item.get("deletedAt"));
  }

  /** A listed row: every stored column but the password envelope, which stays {@code null}, and its opened details. */
  private Listed row(UUID owner, Tuple values) {
    VaultAnchorRow row = new VaultAnchorRow(values.get(0, UUID.class), owner, values.get(1, Long.class), null,
      values.get(2, String.class), values.get(3, String.class), values.get(4, String.class),
      values.get(5, String.class), VaultItem.stored(values.get(6, Instant.class)),
      VaultItem.stored(values.get(7, Instant.class)), values.get(8, Integer.class), values.get(9, Integer.class),
      VaultItem.stored(values.get(10, Instant.class)), VaultItem.stored(values.get(11, Instant.class)),
      values.get(15, byte[].class), values.get(12, String.class), values.get(13, Integer.class),
      values.get(14, UUID.class), values.get(16, String.class), VaultItem.stored(values.get(17, Instant.class)));
    VaultItemMetadata metadata;
    try {
      metadata = seal.open(owner, row.id(), row.generation(), row.metadataEnvelope(), row.policyId(), row.aadVersion(),
        row.label(), row.url(), row.username(), row.itemRules());
    } catch (VaultItemMetadataUnreadable refused) {
      metadata = null;
    }
    return new Listed(row, metadata);
  }

  /**
   * The text search: a case-insensitive substring of the label, the URL or the username, or of the one field asked for.
   * {@link VaultSearch} folds the query as before; each field is folded as PostgreSQL's {@code lower()} folded it (see
   * {@link #fold}), so a search finds what the database's {@code LIKE} found.
   */
  static boolean matchesText(VaultItemMetadata metadata, VaultSearch search) {
    if (search.query().isEmpty())
      return true;
    if (metadata == null)
      return false;
    return switch (search.field()) {
      case ALL -> contains(metadata.label(), search.query()) || contains(metadata.url(), search.query())
        || contains(metadata.username(), search.query());
      case LABEL -> contains(metadata.label(), search.query());
      case URL -> contains(metadata.url(), search.query());
      case USERNAME -> contains(metadata.username(), search.query());
    };
  }

  private static boolean contains(String value, String query) {
    return value != null && fold(value).contains(query);
  }

  /**
   * Each code point to its simple lower case, as PostgreSQL's {@code lower()} does under a UTF-8 locale: {@code İ}
   * becomes {@code i}, where {@link String#toLowerCase} would add a combining dot.
   */
  static String fold(String value) {
    StringBuilder folded = new StringBuilder(value.length());
    value.codePoints().map(Character::toLowerCase).forEach(folded::appendCodePoint);
    return folded.toString();
  }

  /**
   * The list's order. Labels compare as the database's language order did, case folded first: a root-locale collator,
   * which puts accented letters beside their base letter, then the ID so that every page is stable.
   */
  static Comparator<Listed> order(VaultSearch.Order order) {
    Collator collator = Collator.getInstance(Locale.ROOT);
    collator.setStrength(Collator.TERTIARY);
    Map<Listed, CollationKey> keys = new IdentityHashMap<>();
    Function<Listed, CollationKey> key = row -> keys.computeIfAbsent(row,
      listed -> listed.metadata() == null || listed.metadata().label() == null
        ? null
        : collator.getCollationKey(fold(listed.metadata().label())));
    Comparator<Listed> byLabel = Comparator.comparing(key, Comparator.nullsLast(Comparator.naturalOrder()));
    Comparator<Listed> byId = Comparator.comparing(listed -> listed.row().id());
    if (order == VaultSearch.Order.EXPIRY)
      return Comparator
        .comparing((Listed listed) -> listed.row().expiresAt(), Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(byLabel).thenComparing(byId);
    return byLabel.thenComparing(byId);
  }

  private Predicate[] filters(CriteriaBuilder cb, Root<VaultItem> item, UUID owner, VaultSearch search, Instant asOf) {
    var predicates = new ArrayList<Predicate>();
    predicates.add(cb.equal(item.get("userId"), owner));
    predicates.add(inVault(cb, item));
    predicates.add(expiry(cb, item, search.expiry(), asOf));
    if (search.itemId() != null)
      predicates.add(cb.equal(item.get("id"), search.itemId()));
    if (search.kind() != null)
      predicates.add(cb.equal(item.get("kind"), search.kind().wireValue()));
    return predicates.toArray(Predicate[]::new);
  }

  private static jakarta.persistence.criteria.Expression<Long> bucketCount(CriteriaBuilder cb, Predicate predicate) {
    return cb.coalesce(cb.sum(cb.<Long>selectCase().when(predicate, 1L).otherwise(0L)), 0L);
  }

  private static Predicate expiry(CriteriaBuilder cb, Root<VaultItem> item, VaultSearch.Expiry group, Instant asOf) {
    var expires = item.<Instant>get("expiresAt");
    Instant day14 = asOf.plus(14, ChronoUnit.DAYS), day30 = asOf.plus(30, ChronoUnit.DAYS);
    return switch (group) {
      case ALL -> cb.conjunction();
      case ATTENTION -> cb.lessThan(expires, day14);
      case EXPIRED -> cb.lessThanOrEqualTo(expires, asOf);
      case SOON -> cb.and(cb.greaterThan(expires, asOf), cb.lessThan(expires, day14));
      case UPCOMING -> cb.and(cb.greaterThanOrEqualTo(expires, day14), cb.lessThan(expires, day30));
      case LATER -> cb.greaterThanOrEqualTo(expires, day30);
      case UNSET -> cb.isNull(expires);
    };
  }
}
