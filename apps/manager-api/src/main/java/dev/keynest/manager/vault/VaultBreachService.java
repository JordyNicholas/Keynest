package dev.keynest.manager.vault;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.keyring.DataKeyWrapFailure;
import dev.keynest.manager.policy.SiteRulesCatalog;
import dev.keynest.policy.kind.CredentialKind;
import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ADR-0045 §5: which saved items a breach affects, from the site or company and the date the owner confirmed. It uses no
 * AI and works without it. Like the health report (ADR-0028) it reads only the owner's own items through the normal read
 * path, opens passwords in memory to find the ones shared with an affected item, and stores nothing.
 */
@Service
public class VaultBreachService {
  static final int MAX_NAMED = 5;
  static final int MAX_NAME = 100;
  /** Breaches before this are refused as a typing mistake. */
  private static final LocalDate EARLIEST = LocalDate.of(1990, 1, 1);
  /** A day ends last at UTC-12, twelve hours after it ends in UTC. */
  private static final int LAST_ZONE_HOURS = 12;

  private final VaultItemRepository items;
  private final VaultAnchor anchor;
  private final VaultService vault;
  private final SiteRulesCatalog sites;
  private final Clock clock;

  public VaultBreachService(VaultItemRepository items, VaultAnchor anchor, VaultService vault, SiteRulesCatalog sites,
    Clock clock) {
    this.items = items;
    this.anchor = anchor;
    this.vault = vault;
    this.sites = sites;
    this.clock = clock;
  }

  /** What Keynest knows about an affected item's password and the breach. */
  public enum Status {
    /** Not changed in Keynest since the breach: change it. */
    CHANGE,
    /** Changed in Keynest after the breach. */
    CHANGED_SINCE,
    /** Added to Keynest after the breach and not changed since: Keynest can't know how old the password is. */
    ADDED_SINCE,
    /** No date was given, so Keynest can't compare: change it. */
    NO_DATE
  }

  /** The request isn't one this check can answer; nothing was read. */
  public static final class Invalid extends RuntimeException {
    private static final long serialVersionUID = 1L;

    Invalid() {
      super("invalid breach check", null, false, false);
    }
  }

  @Transactional(readOnly = true)
  public Report check(UserAccount owner, Search search) {
    Searched asked = searched(search);
    BreachMatch match = new BreachMatch(asked.sites(), asked.companies());
    Instant over = asked.lastDay() == null
      ? null
      : asked.lastDay().plusDays(1).atStartOfDay(ZoneOffset.UTC).plusHours(LAST_ZONE_HOURS).toInstant();
    Map<UUID, VaultAnchor.Mismatch> mismatched = new HashMap<>();
    List<VaultItem> found = anchor.listing(mismatched, () -> items.findByUserIdOrderByUpdatedAtDesc(owner.getId()));
    List<VaultItem> readable = new ArrayList<>();
    int unchecked = anchor.missing(owner.getId(), found.stream().map(VaultItem::getId).toList()).size();
    for (VaultItem item : found) {
      if (mismatched.containsKey(item.getId()))
        unchecked++;
      else if (item.isDeleted())
        continue;
      else if (item.isMetadataUnreadable())
        unchecked++;
      else
        readable.add(item);
    }
    Map<UUID, BreachMatch.Strength> affected = new HashMap<>();
    for (VaultItem item : readable) {
      BreachMatch.Strength strength = match.of(item.getLabel(), item.getUrl());
      if (strength != null)
        affected.put(item.getId(), strength);
    }
    // Recovery codes and authenticator keys of an affected login belong to it, whatever their own label says.
    for (VaultItem item : readable) {
      BreachMatch.Strength login = item.getForItem() == null ? null : affected.get(item.getForItem());
      if (login != null)
        affected.merge(item.getId(), login, (own, linked) -> own == BreachMatch.Strength.SITE ? own : linked);
    }
    Shared shared = affected.isEmpty() ? Shared.NONE : shared(readable, affected.keySet());
    List<Affected> answer = readable.stream().filter(item -> affected.containsKey(item.getId()))
      .map(item -> affected(item, affected.get(item.getId()), over, shared))
      .sorted(Comparator.comparing(Affected::match).thenComparing(Affected::status)).toList();
    return new Report(asked, answer, unchecked, shared.notCompared());
  }

  private Affected affected(VaultItem item, BreachMatch.Strength strength, Instant over, Shared shared) {
    Status status = status(item, over);
    // A password changed since the breach isn't the exposed one, so what shares it now isn't exposed either.
    List<Ref> with = status == Status.CHANGED_SINCE ? List.of() : shared.with().getOrDefault(item.getId(), List.of());
    return new Affected(item.getId(), item.getLabel(), item.getUsername(), item.getKind(), strength, status,
      changed(item) ? item.getLastRotatedAt() : null, item.getCreatedAt(), link(item), with);
  }

  /**
   * Whether the password was replaced in Keynest. Adding an item records the same moment as its first password date, and
   * says nothing about how old that password already was.
   */
  private static boolean changed(VaultItem item) {
    return item.getLastRotatedAt() != null && item.getLastRotatedAt().isAfter(item.getCreatedAt());
  }

  private static Status status(VaultItem item, Instant over) {
    if (over == null)
      return Status.NO_DATE;
    Instant set = item.getLastRotatedAt() != null ? item.getLastRotatedAt() : item.getCreatedAt();
    if (set.isBefore(over))
      return Status.CHANGE;
    return changed(item) ? Status.CHANGED_SINCE : Status.ADDED_SINCE;
  }

  /** Keynest's own change-password link for a login (ADR-0030 §4), never one from a notice. */
  private String link(VaultItem item) {
    return item.getKind().equals(CredentialKind.LOGIN.wireValue()) ? sites.changePasswordUrl(item.getUrl()) : null;
  }

  /** The other items that hold the same secret as an affected one, and how many secrets couldn't be opened. */
  private record Shared(Map<UUID, List<Ref>> with, int notCompared) {
    static final Shared NONE = new Shared(Map.of(), 0);
  }

  private Shared shared(List<VaultItem> readable, Set<UUID> affected) {
    Map<ByteBuffer, List<VaultItem>> byTag = new HashMap<>();
    int notCompared = 0;
    try (SecretTags tags = new SecretTags()) {
      for (VaultItem item : readable) {
        if (!VaultHealthService.REUSE_KINDS.contains(CredentialKind.fromWire(item.getKind())))
          continue;
        byte[] plaintext;
        try {
          plaintext = vault.openPasswordBytes(item);
        } catch (VaultItemKindMismatch | DataKeyWrapFailure | IllegalArgumentException
          | IllegalStateException refused) {
          // The read path's own refusals, as in the health report.
          notCompared++;
          continue;
        }
        try {
          byTag.computeIfAbsent(tags.of(plaintext), ignored -> new ArrayList<>()).add(item);
        } finally {
          Arrays.fill(plaintext, (byte) 0);
        }
      }
      Map<UUID, List<Ref>> with = new HashMap<>();
      for (List<VaultItem> group : byTag.values()) {
        for (VaultItem item : group) {
          if (affected.contains(item.getId()))
            with.put(item.getId(), group.stream().filter(other -> !other.getId().equals(item.getId()))
              .map(other -> new Ref(other.getId(), other.getLabel(), link(other))).toList());
        }
      }
      return new Shared(with, notCompared);
    }
  }

  private Searched searched(Search search) {
    Set<String> hosts = new LinkedHashSet<>();
    Set<String> companies = new LinkedHashSet<>();
    for (String site : named(search.sites())) {
      String host = BreachMatch.host(site);
      if (host == null || BreachMatch.registry(host))
        throw new Invalid();
      hosts.add(host);
    }
    for (String company : named(search.companies())) {
      if (BreachMatch.words(company).isEmpty())
        throw new Invalid();
      companies.add(company.strip());
    }
    if (hosts.isEmpty() && companies.isEmpty())
      throw new Invalid();
    LocalDate day = search.lastDay();
    // Tomorrow in UTC is already today east of it.
    if (day != null
      && (day.isBefore(EARLIEST) || day.isAfter(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).plusDays(1))))
      throw new Invalid();
    return new Searched(List.copyOf(hosts), List.copyOf(companies), day);
  }

  private static List<String> named(List<String> names) {
    if (names.size() > MAX_NAMED || names.stream().anyMatch(name -> name.isBlank() || name.length() > MAX_NAME))
      throw new Invalid();
    return names;
  }

  /**
   * What to look for.
   *
   * @param sites     site names or addresses, at most {@value #MAX_NAMED}
   * @param companies company names, at most {@value #MAX_NAMED}
   * @param lastDay   the last day the data could have been taken, or {@code null} when nobody knows
   */
  public record Search(List<String> sites, List<String> companies, LocalDate lastDay) {
    public Search {
      sites = List.copyOf(sites);
      companies = List.copyOf(companies);
    }

    /** Debug logging prints no site (T11). */
    @Override
    public String toString() {
      return "Search[redacted]";
    }
  }

  /** What was looked for, so the answer never reads as being about anything else. */
  public record Searched(List<String> sites, List<String> companies, LocalDate lastDay) {
    public Searched {
      sites = List.copyOf(sites);
      companies = List.copyOf(companies);
    }

    @Override
    public String toString() {
      return "Searched[redacted]";
    }
  }

  /**
   * The answer. An empty {@code affected} means that no saved item matched these names, never that the owner is safe.
   *
   * @param uncheckedCount   items whose details Keynest can't read, so nobody knows whether they match
   * @param notComparedCount items whose secret couldn't be opened to look for shared ones
   */
  public record Report(Searched searched, List<Affected> affected, int uncheckedCount, int notComparedCount) {
    public Report {
      affected = List.copyOf(affected);
    }

    @Override
    public String toString() {
      return "Report[redacted]";
    }
  }

  /**
   * One item at the site or company.
   *
   * @param match             {@code SITE}, or {@code NAME} when only the name is the same
   * @param lastChangedAt     when its password was last changed in Keynest, or {@code null}
   * @param addedAt           when it was added to Keynest
   * @param changePasswordUrl Keynest's own link for a login, or {@code null}
   * @param sharedWith        other items with the same secret
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Affected(UUID id, String label, String username, String kind, BreachMatch.Strength match, Status status,
    Instant lastChangedAt, Instant addedAt, String changePasswordUrl, List<Ref> sharedWith) {
    public Affected {
      sharedWith = List.copyOf(sharedWith);
    }
  }

  /** Another item that holds the same secret. */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Ref(UUID id, String label, String changePasswordUrl) {
  }
}
