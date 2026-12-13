package dev.keynest.manager.anchor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A user's current anchor: the result of replaying their log in order (ADR-0025 §2), with what the log needs to append
 * the next record. It holds the committed state of each item and the unresolved intent, if any, of each item.
 *
 * <p>
 * The log updates it only after an append is on disk. Methods are synchronized, so checks may read it while a write
 * holding the vault writer lock updates it.
 */
public final class AnchorState {

  private final UUID userId;
  private final String masterKeyId;
  private final Map<UUID, AnchorItemState> items;
  private final Map<UUID, AnchorChange> intents;
  private long lastSequence;
  private byte[] lastMac;
  private long fileSize;
  private long recordsSinceSnapshot;
  private boolean discardedTail;
  private long loadedFileSize;
  private boolean broken;

  AnchorState(UUID userId, long sequence, AnchorRecord.Snapshot snapshot, byte[] mac, long fileSize) {
    this.userId = Objects.requireNonNull(userId, "userId");
    this.masterKeyId = snapshot.masterKeyId();
    this.items = new HashMap<>(snapshot.items());
    this.intents = new HashMap<>(snapshot.intents());
    checkIntents(items, intents);
    this.lastSequence = sequence;
    this.lastMac = mac.clone();
    this.fileSize = fileSize;
  }

  public UUID userId() {
    return userId;
  }

  /** The master key this log's keys derive from (ADR-0025 §2: each log names its key). */
  public String masterKeyId() {
    return masterKeyId;
  }

  /** The item's committed state in the anchor, or empty when the anchor does not hold the item. */
  public synchronized Optional<AnchorItemState> item(UUID itemId) {
    return Optional.ofNullable(items.get(itemId));
  }

  /** The item's unresolved intent, if a write recorded one and has not resolved it yet. */
  public synchronized Optional<AnchorChange> intent(UUID itemId) {
    return Optional.ofNullable(intents.get(itemId));
  }

  /** A copy of the committed items, in item ID order. */
  public synchronized Map<UUID, AnchorItemState> items() {
    return new TreeMap<>(items);
  }

  /** A copy of the unresolved intents, in item ID order. */
  public synchronized Map<UUID, AnchorChange> intents() {
    return new TreeMap<>(intents);
  }

  public synchronized long lastSequence() {
    return lastSequence;
  }

  /** Records appended since the log's snapshot, which compaction compares with its threshold. */
  public synchronized long recordsSinceSnapshot() {
    return recordsSinceSnapshot;
  }

  /**
   * True when loading found an incomplete final record, which a crash during an append leaves, and ignored it. The next
   * append cuts it off.
   */
  public synchronized boolean discardedTail() {
    return discardedTail;
  }

  /** True when a failed append left the file in a state this object no longer describes; the log must be reloaded. */
  public synchronized boolean broken() {
    return broken;
  }

  synchronized byte[] lastMac() {
    return lastMac.clone();
  }

  synchronized long fileSize() {
    return fileSize;
  }

  /** The size of the file as loaded, including an ignored incomplete final record. */
  synchronized long loadedFileSize() {
    return loadedFileSize;
  }

  synchronized void markDiscardedTail(long loadedSize) {
    discardedTail = true;
    loadedFileSize = loadedSize;
  }

  /** The incomplete final record is gone: the file now ends where this state says. */
  synchronized void tailCut() {
    loadedFileSize = fileSize;
  }

  synchronized void markBroken() {
    broken = true;
  }

  /**
   * Refuses {@code records} unless each follows from the state the ones before it leave; changes nothing. Runs them
   * against a copy, so the rules live in one place ({@link #step}).
   */
  synchronized void check(List<AnchorRecord> records) {
    Map<UUID, AnchorItemState> itemsCopy = new HashMap<>(items);
    Map<UUID, AnchorChange> intentsCopy = new HashMap<>(intents);
    for (AnchorRecord record : records)
      step(itemsCopy, intentsCopy, record);
  }

  /** Applies records that {@link #check} accepted and that are now on disk. */
  synchronized void apply(List<AnchorRecord> records, long lastRecordSequence, byte[] mac, long newFileSize) {
    for (AnchorRecord record : records) {
      step(items, intents, record);
      recordsSinceSnapshot = record instanceof AnchorRecord.Snapshot ? 0 : recordsSinceSnapshot + 1;
    }
    lastSequence = lastRecordSequence;
    lastMac = mac.clone();
    fileSize = newFileSize;
  }

  /**
   * The log's rules for one record after the first: a snapshot names this log's key and replaces the anchor; an item
   * has at most one unresolved intent; a removal needs the item; commit and abort need an intent.
   */
  private void step(Map<UUID, AnchorItemState> items, Map<UUID, AnchorChange> intents, AnchorRecord record) {
    switch (record) {
      case AnchorRecord.Snapshot snapshot -> {
        if (!snapshot.masterKeyId().equals(masterKeyId))
          throw malformed();
        checkIntents(snapshot.items(), snapshot.intents());
        items.clear();
        items.putAll(snapshot.items());
        intents.clear();
        intents.putAll(snapshot.intents());
      }
      case AnchorRecord.Pending pending -> {
        if (intents.containsKey(pending.itemId()))
          throw malformed();
        intents.put(pending.itemId(), AnchorChange.to(pending.next()));
      }
      case AnchorRecord.Delete delete -> {
        if (intents.containsKey(delete.itemId()) || !items.containsKey(delete.itemId()))
          throw malformed();
        intents.put(delete.itemId(), AnchorChange.removal());
      }
      case AnchorRecord.Commit commit -> {
        AnchorChange change = intents.remove(commit.itemId());
        if (change == null)
          throw malformed();
        if (change.removes())
          items.remove(commit.itemId());
        else
          items.put(commit.itemId(), change.next().orElseThrow());
      }
      case AnchorRecord.Abort abort -> {
        if (intents.remove(abort.itemId()) == null)
          throw malformed();
      }
    }
  }

  private static void checkIntents(Map<UUID, AnchorItemState> items, Map<UUID, AnchorChange> intents) {
    for (Map.Entry<UUID, AnchorChange> intent : intents.entrySet())
      if (intent.getValue().removes() && !items.containsKey(intent.getKey()))
        throw malformed();
  }

  private static AnchorLogException malformed() {
    return new AnchorLogException(AnchorLogException.Reason.MALFORMED);
  }

  @Override
  public synchronized String toString() {
    return "AnchorState[" + items.size() + " items, " + intents.size() + " intents]";
  }
}
