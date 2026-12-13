package dev.keynest.manager.anchor;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One record of a user's anchor log (ADR-0025 §2). The log assigns sequence numbers and the MAC chain.
 *
 * <ul>
 * <li>{@link Snapshot}: the first record of every log. It names the master key the log's keys derive from and holds the
 * user's current anchor and any unresolved intents. A new log starts with an empty one; compaction and re-signing write
 * a full one.</li>
 * <li>{@link Pending}: step 1 of a write that gives an item a new state.</li>
 * <li>{@link Delete}: step 1 of a write that removes an item (the ADR's {@code delete} record).</li>
 * <li>{@link Commit} and {@link Abort}: step 3, resolving the item's intent.</li>
 * </ul>
 */
public sealed interface AnchorRecord {

  /** The first record of a log. Maps are copied and kept in item ID order. */
  record Snapshot(String masterKeyId, Map<UUID, AnchorItemState> items,
    Map<UUID, AnchorChange> intents) implements AnchorRecord {

    public Snapshot {
      Objects.requireNonNull(masterKeyId, "masterKeyId");
      items = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(items, "items")));
      intents = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(intents, "intents")));
    }
  }

  /** The intent to give an item a new state. */
  record Pending(UUID itemId, AnchorItemState next) implements AnchorRecord {

    public Pending {
      Objects.requireNonNull(itemId, "itemId");
      Objects.requireNonNull(next, "next");
    }
  }

  /** The intent to remove an item. */
  record Delete(UUID itemId) implements AnchorRecord {

    public Delete {
      Objects.requireNonNull(itemId, "itemId");
    }
  }

  /** The item's intent was committed. */
  record Commit(UUID itemId) implements AnchorRecord {

    public Commit {
      Objects.requireNonNull(itemId, "itemId");
    }
  }

  /** The item's intent is known to have rolled back. */
  record Abort(UUID itemId) implements AnchorRecord {

    public Abort {
      Objects.requireNonNull(itemId, "itemId");
    }
  }
}
