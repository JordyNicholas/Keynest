package dev.keynest.manager.keyring;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The keyring a restore writes (ADR-0026 §5): the current keyring, when there is one, merged with a keyring backup.
 *
 * <ul>
 * <li>Every key of both files is kept. One key ID with different bytes or a different demo mark in the two files refuses
 * the restore: that is damage or tampering.</li>
 * <li>A key whose bytes the current file removed after retention gets them back from the backup, in its current state
 * and date. The startup sweep then reopens it while stored data keys still name it, and retention counts from its
 * original retirement.</li>
 * <li>With a current keyring, its active and pending keys stay. A key only the backup has joins as {@code retired}
 * (keeping its retirement date if it was already retired), or as the legacy key if the current file has none.</li>
 * <li>With no current keyring, the backup's keys are taken as they are. If stored data keys are wrapped under the
 * backup's pending key, a rotation happened after the backup: the merge completes it.</li>
 * <li>The operation counter becomes one more than the larger of the two, and the epoch is regenerated, so every code
 * made before the restore stops matching. The backup confirmation date comes from the current file, or from the backup
 * when there is none; completing a rotation clears it.</li>
 * </ul>
 */
final class KeyringMerge {

  /**
   * The merged keyring and what the merge did, for the log and the restore code.
   *
   * @param keyring           the merged keyring, which the caller destroys
   * @param added             keys only the backup had
   * @param present           keys both files had
   * @param bytesRestored     present keys whose removed bytes came back from the backup
   * @param completesRotation whether the merge activated the backup's pending key
   */
  record Result(KeyringFile keyring, int added, int present, int bytesRestored, boolean completesRotation) {
  }

  private KeyringMerge() {
  }

  /**
   * Merges {@code backup} into {@code current} ({@code null} when the keyring file was lost). Neither input is changed
   * or destroyed. {@code wrappingKeyIds} are the master key IDs stored data keys are wrapped with.
   */
  static Result merge(KeyringFile current, KeyringFile backup, Set<String> wrappingKeyIds, SecureRandom random,
    Instant now) {
    Objects.requireNonNull(backup, "backup");
    Objects.requireNonNull(wrappingKeyIds, "wrappingKeyIds");
    byte[] epoch = new byte[KeyringFile.EPOCH_BYTES];
    random.nextBytes(epoch);
    if (current == null)
      return fromBackup(backup, wrappingKeyIds, epoch, random, now);
    if (wrappingKeyIds.contains(current.pending().id()))
      // ADR-0026 §5 keeps the current active and pending keys. Stored data already using the pending key means this
      // file predates a rotation, for example a state directory copy put back: only the lost-keyring path completes it.
      throw new IllegalStateException("keynest.keyring.restore refused: stored data keys already use the current "
        + "keyring's pending master key, so the keyring file is older than the database. Move it out of the Keynest "
        + "state directory and restore from the keyring backup alone, which completes the rotation");
    Map<String, MasterKey> fromBackup = new LinkedHashMap<>();
    backup.keys().forEach(key -> fromBackup.put(key.id(), key));
    List<MasterKey> keys = new ArrayList<>(current.keys().size() + backup.keys().size());
    int present = 0;
    int bytesRestored = 0;
    try {
      for (MasterKey key : current.keys()) {
        MasterKey other = fromBackup.remove(key.id());
        if (other == null) {
          keys.add(key.inState(key.state(), key.since()));
          continue;
        }
        present++;
        if (other.demo() != key.demo() || key.hasKeyBytes() && other.hasKeyBytes() && !sameBytes(key, other))
          throw conflict();
        if (!key.hasKeyBytes() && other.hasKeyBytes()) {
          keys.add(withBytesOf(key, other));
          bytesRestored++;
        } else {
          keys.add(key.inState(key.state(), key.since()));
        }
      }
      boolean hasLegacy = current.legacy().isPresent();
      for (MasterKey key : fromBackup.values()) {
        if (key.state() == MasterKeyState.LEGACY && hasLegacy)
          throw new IllegalStateException(
            "keynest.keyring.restore refused: the backup and the current keyring hold " + "different legacy keys");
        MasterKeyState state = key.state() == MasterKeyState.LEGACY ? MasterKeyState.LEGACY : MasterKeyState.RETIRED;
        Instant since = key.state() == MasterKeyState.LEGACY || key.state() == MasterKeyState.RETIRED
          ? key.since()
          : now;
        keys.add(key.inState(state, since));
      }
      requireRoom(keys.size());
      long counter = Math.max(current.counter(), backup.counter()) + 1;
      KeyringFile merged = build(epoch, counter, current.lastBackup().orElse(null), keys);
      return new Result(merged, fromBackup.size(), present, bytesRestored, false);
    } catch (RuntimeException e) {
      keys.forEach(MasterKey::destroy);
      throw e;
    }
  }

  private static Result fromBackup(KeyringFile backup, Set<String> wrappingKeyIds, byte[] epoch, SecureRandom random,
    Instant now) {
    long counter = backup.counter() + 1;
    if (!wrappingKeyIds.contains(backup.pending().id())) {
      List<MasterKey> keys = backup.keys().stream().map(key -> key.inState(key.state(), key.since())).toList();
      return new Result(build(epoch, counter, backup.lastBackup().orElse(null), new ArrayList<>(keys)),
        backup.keys().size(), 0, 0, false);
    }
    // A rotation happened after this backup: stored data keys are already wrapped under its pending key.
    requireRoom(backup.keys().size() + 1);
    KeyringFile rotated = backup.rotated(random, now);
    try {
      List<MasterKey> keys = rotated.keys().stream().map(key -> key.inState(key.state(), key.since())).toList();
      // The new pending key is in no backup, so the confirmation is cleared and the next rotation waits for one.
      return new Result(build(epoch, counter, null, new ArrayList<>(keys)), backup.keys().size(), 0, 0, true);
    } finally {
      rotated.destroy();
    }
  }

  /** The keyring holding {@code keys}, which it then owns; on a refusal they are destroyed. */
  private static KeyringFile build(byte[] epoch, long counter, Instant lastBackup, List<MasterKey> keys) {
    try {
      return new KeyringFile(epoch, counter, lastBackup, keys);
    } catch (IllegalArgumentException e) {
      keys.forEach(MasterKey::destroy);
      throw new IllegalStateException("keynest.keyring.restore refused: the merged keyring breaks the keyring rules");
    }
  }

  private static void requireRoom(int keys) {
    if (keys > KeyringFile.MAX_KEYS)
      throw new IllegalStateException("keynest.keyring.restore refused: the merged keyring would hold " + keys
        + " master keys, more than the " + KeyringFile.MAX_KEYS + " a keyring file can hold");
  }

  private static boolean sameBytes(MasterKey a, MasterKey b) {
    return MessageDigest.isEqual(a.keyBytesForEncoding(), b.keyBytesForEncoding());
  }

  /** {@code key} as it stands, with the bytes of {@code source}. */
  private static MasterKey withBytesOf(MasterKey key, MasterKey source) {
    byte[] bytes = source.keyCopy();
    try {
      return new MasterKey(key.id(), key.state(), key.demo(), key.createdAt(), key.since(), bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  private static IllegalStateException conflict() {
    return new IllegalStateException("keynest.keyring.restore refused: a key ID appears in both the backup and the "
      + "current keyring with different key bytes or demo marks, which means damage or tampering");
  }
}
