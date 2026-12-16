package dev.keynest.policy.charset;

import java.util.BitSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A set of printable ASCII characters made of named classes and custom characters.
 */
public final class CharacterSet {

  /** Most characters in one custom set: every printable ASCII character once. */
  public static final int MAX_CUSTOM_CHARACTERS = 95;

  private static final char FIRST_PRINTABLE = ' ';
  private static final char LAST_PRINTABLE = '~';

  private final Set<CharacterClass> classes;
  private final String customCharacters;
  private final BitSet members;

  private CharacterSet(Set<CharacterClass> classes, String customCharacters, BitSet members) {
    this.classes = Set.copyOf(classes);
    this.customCharacters = customCharacters;
    this.members = members;
  }

  /**
   * Builds a set from named classes and custom characters. The result is canonical: it lists every class whose
   * characters it holds in full, and the custom characters are the remaining members in ASCII order. Two sets with the
   * same members are therefore equal however they were written.
   *
   * @throws IllegalArgumentException when the set is empty, too long or holds a character outside printable ASCII
   */
  public static CharacterSet of(List<CharacterClass> classes, String customCharacters) {
    Objects.requireNonNull(classes, "classes");
    String custom = customCharacters == null ? "" : customCharacters;
    if (custom.length() > MAX_CUSTOM_CHARACTERS) {
      throw new IllegalArgumentException(
        "a custom character set holds at most " + MAX_CUSTOM_CHARACTERS + " characters");
    }
    BitSet bits = new BitSet(LAST_PRINTABLE + 1);
    for (CharacterClass characterClass : classes) {
      characterClass.characters().chars().forEach(bits::set);
    }
    for (int i = 0; i < custom.length(); i++) {
      char c = custom.charAt(i);
      if (c < FIRST_PRINTABLE || c > LAST_PRINTABLE) {
        throw new IllegalArgumentException("character sets hold printable ASCII only");
      }
      bits.set(c);
    }
    return ofMembers(bits);
  }

  /** The canonical set holding exactly {@code members} (printable ASCII code points). */
  static CharacterSet ofMembers(BitSet members) {
    if (members.isEmpty()) {
      throw new IllegalArgumentException("a character set must not be empty");
    }
    BitSet bits = (BitSet) members.clone();
    EnumSet<CharacterClass> named = EnumSet.noneOf(CharacterClass.class);
    BitSet rest = (BitSet) bits.clone();
    for (CharacterClass characterClass : CharacterClass.values()) {
      if (characterClass.characters().chars().allMatch(bits::get)) {
        named.add(characterClass);
        characterClass.characters().chars().forEach(rest::clear);
      }
    }
    StringBuilder ordered = new StringBuilder();
    rest.stream().forEach(c -> ordered.append((char) c));
    return new CharacterSet(Set.copyOf(named), ordered.toString(), bits);
  }

  /** Every printable ASCII character, space included. */
  public static CharacterSet asciiPrintable() {
    return of(List.of(CharacterClass.values()), "");
  }

  /** Members of this set that are also in {@code other}, or {@code null} when none are. */
  public CharacterSet intersect(CharacterSet other) {
    BitSet bits = (BitSet) members.clone();
    bits.and(other.members);
    return bits.isEmpty() ? null : ofMembers(bits);
  }

  /** This set without the characters of {@code removed}, or {@code null} when nothing is left. */
  public CharacterSet without(String removed) {
    BitSet bits = (BitSet) members.clone();
    removed.chars().filter(c -> c >= FIRST_PRINTABLE && c <= LAST_PRINTABLE).forEach(bits::clear);
    return bits.isEmpty() ? null : ofMembers(bits);
  }

  /** The members of this set and of {@code other}. */
  public CharacterSet union(CharacterSet other) {
    BitSet bits = (BitSet) members.clone();
    bits.or(other.members);
    return ofMembers(bits);
  }

  public static CharacterSet of(CharacterClass... classes) {
    return of(List.of(classes), "");
  }

  /** Every class this set holds in full. */
  public Set<CharacterClass> classes() {
    return classes;
  }

  /** Members not covered by {@link #classes()}, in ASCII order. */
  public String customCharacters() {
    return customCharacters;
  }

  public boolean contains(int c) {
    return c >= FIRST_PRINTABLE && c <= LAST_PRINTABLE && members.get(c);
  }

  /** Every member, in ASCII order. */
  public String characters() {
    StringBuilder sb = new StringBuilder(members.cardinality());
    members.stream().forEach(c -> sb.append((char) c));
    return sb.toString();
  }

  public int size() {
    return members.cardinality();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof CharacterSet that && members.equals(that.members);
  }

  @Override
  public int hashCode() {
    return members.hashCode();
  }

  @Override
  public String toString() {
    return "CharacterSet" + classes + "[" + customCharacters + "]";
  }
}
