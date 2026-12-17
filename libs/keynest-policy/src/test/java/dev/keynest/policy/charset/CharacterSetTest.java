package dev.keynest.policy.charset;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CharacterSetTest {

  @Test
  void customCharactersThatFillAClassBecomeThatClass() {
    CharacterSet written = CharacterSet.of(List.of(), "ZYXWVUTSRQPONMLKJIHGFEDCBA!");
    assertEquals(Set.of(CharacterClass.UPPER), written.classes());
    assertEquals("!", written.customCharacters());
    assertEquals(CharacterSet.of(List.of(CharacterClass.UPPER), "!!"), written);
  }

  @Test
  void customCharactersAreDeduplicatedAndOrdered() {
    CharacterSet set = CharacterSet.of(List.of(CharacterClass.DIGIT), "b5a_b");
    assertEquals("_ab", set.customCharacters());
    assertEquals(13, set.size());
    assertTrue(set.contains('5'));
    assertFalse(set.contains('c'));
    assertFalse(set.contains('é'));
  }

  @Test
  void specialIncludesSpaceAndEveryPrintableSymbol() {
    String special = CharacterClass.SPECIAL.characters();
    assertEquals(33, special.length());
    assertTrue(special.startsWith(" ") && special.contains("\\") && special.contains("`") && special.contains("~"));
    assertEquals(95, CharacterSet.asciiPrintable().size());
  }

  @Test
  void refusesEmptyLongOrNonPrintableSets() {
    assertThrows(IllegalArgumentException.class, () -> CharacterSet.of(List.of(), ""));
    assertThrows(IllegalArgumentException.class, () -> CharacterSet.of(List.of(), "a".repeat(96)));
    assertThrows(IllegalArgumentException.class, () -> CharacterSet.of(List.of(), "ß"));
    assertThrows(IllegalArgumentException.class, () -> CharacterSet.of(List.of(), "\t"));
  }

  @Test
  void setOperations() {
    CharacterSet letters = CharacterSet.of(CharacterClass.UPPER, CharacterClass.LOWER);
    CharacterSet upper = CharacterSet.of(CharacterClass.UPPER);
    assertEquals(upper, letters.intersect(upper));
    assertNull(upper.intersect(CharacterSet.of(CharacterClass.DIGIT)));
    assertTrue(upper.without("O").classes().isEmpty());
    assertEquals(25, upper.without("O").size());
    assertNull(CharacterSet.of(List.of(), "a").without("a"));
    assertEquals(letters, upper.union(CharacterSet.of(CharacterClass.LOWER)));
  }

  @Test
  void classNamesReadCaseInsensitivelyAndRefuseUnknownNames() {
    assertEquals(CharacterClass.UPPER, CharacterClass.fromWire("Upper"));
    assertThrows(IllegalArgumentException.class, () -> CharacterClass.fromWire("emoji"));
  }

  @Test
  void rulesHoldAtMostEightGroups() {
    CharacterSet digit = CharacterSet.of(CharacterClass.DIGIT);
    assertThrows(IllegalArgumentException.class, () -> new CharacterRules(digit, Collections.nCopies(9, digit)));
  }
}
