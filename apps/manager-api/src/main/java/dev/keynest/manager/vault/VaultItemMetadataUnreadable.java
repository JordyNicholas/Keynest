package dev.keynest.manager.vault;

/**
 * A vault item's sealed metadata does not open, or the metadata floor refuses its plain metadata (ADR-0035 §1, §6). Only
 * a database writer, a lost data key or an older database restored past the floor can cause it: the item's details are
 * never shown or written. The message is fixed and names no item, user or detail.
 */
public final class VaultItemMetadataUnreadable extends RuntimeException {

  static final String MESSAGE = "vault item unavailable: its details cannot be read";

  VaultItemMetadataUnreadable() {
    super(MESSAGE);
  }
}
