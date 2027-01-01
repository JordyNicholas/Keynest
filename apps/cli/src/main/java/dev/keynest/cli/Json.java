package dev.keynest.cli;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the small JSON answers of one route into maps, lists, strings, numbers, booleans and nulls. Strict: anything that
 * isn't JSON, a repeated name or deep nesting is refused, without repeating what was read.
 */
final class Json {
  private static final int MAX_DEPTH = 8;
  private final String text;
  private int at;

  private Json(String text) {
    this.text = text;
  }

  static final class Malformed extends Exception {
    private static final long serialVersionUID = 1L;

    Malformed() {
      super("not the JSON expected", null, false, false);
    }
  }

  static Object read(String text) throws Malformed {
    var reader = new Json(text);
    Object value = reader.value(0);
    reader.blank();
    if (reader.at != text.length())
      throw new Malformed();
    return value;
  }

  private Object value(int depth) throws Malformed {
    if (depth > MAX_DEPTH)
      throw new Malformed();
    blank();
    return switch (peek()) {
      case '{' -> object(depth);
      case '[' -> array(depth);
      case '"' -> string();
      case 't' -> word("true", Boolean.TRUE);
      case 'f' -> word("false", Boolean.FALSE);
      case 'n' -> word("null", null);
      default -> number();
    };
  }

  private Map<String, Object> object(int depth) throws Malformed {
    Map<String, Object> object = new LinkedHashMap<>();
    at++;
    blank();
    if (peek() == '}') {
      at++;
      return object;
    }
    while (true) {
      blank();
      if (peek() != '"')
        throw new Malformed();
      String name = string();
      blank();
      expect(':');
      if (object.containsKey(name))
        throw new Malformed();
      object.put(name, value(depth + 1));
      blank();
      if (peek() == '}') {
        at++;
        return object;
      }
      expect(',');
    }
  }

  private List<Object> array(int depth) throws Malformed {
    List<Object> array = new ArrayList<>();
    at++;
    blank();
    if (peek() == ']') {
      at++;
      return array;
    }
    while (true) {
      array.add(value(depth + 1));
      blank();
      if (peek() == ']') {
        at++;
        return array;
      }
      expect(',');
    }
  }

  private String string() throws Malformed {
    var string = new StringBuilder();
    at++;
    while (true) {
      char c = next();
      if (c == '"')
        return string.toString();
      if (c < 0x20)
        throw new Malformed();
      if (c != '\\') {
        string.append(c);
        continue;
      }
      switch (next()) {
        case '"' -> string.append('"');
        case '\\' -> string.append('\\');
        case '/' -> string.append('/');
        case 'b' -> string.append('\b');
        case 'f' -> string.append('\f');
        case 'n' -> string.append('\n');
        case 'r' -> string.append('\r');
        case 't' -> string.append('\t');
        case 'u' -> string.append(unicode());
        default -> throw new Malformed();
      }
    }
  }

  private char unicode() throws Malformed {
    int code = 0;
    for (int i = 0; i < 4; i++) {
      int digit = "0123456789abcdef".indexOf(Character.toLowerCase(next()));
      if (digit < 0)
        throw new Malformed();
      code = code * 16 + digit;
    }
    return (char) code;
  }

  private Object word(String word, Object value) throws Malformed {
    if (!text.startsWith(word, at))
      throw new Malformed();
    at += word.length();
    return value;
  }

  private Double number() throws Malformed {
    int from = at;
    while (at < text.length() && "+-.0123456789eE".indexOf(text.charAt(at)) >= 0)
      at++;
    String number = text.substring(from, at);
    if (!number.matches("-?(0|[1-9][0-9]{0,30})(\\.[0-9]{1,30})?([eE][+-]?[0-9]{1,3})?"))
      throw new Malformed();
    return Double.valueOf(number);
  }

  private void blank() {
    while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0)
      at++;
  }

  private void expect(char wanted) throws Malformed {
    if (next() != wanted)
      throw new Malformed();
  }

  private char next() throws Malformed {
    char c = peek();
    at++;
    return c;
  }

  private char peek() throws Malformed {
    if (at >= text.length())
      throw new Malformed();
    return text.charAt(at);
  }
}
