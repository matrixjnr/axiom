package com.jsgalactic.axiom.benchmark.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

/**
 * Minimal deterministic JSON rendering for retained evidence; the harness has no JSON dependency.
 */
final class Json {
  private Json() {}

  /**
   * Renders a pre-rendered field in insertion order.
   *
   * @param name field name
   * @param value already rendered JSON value
   * @return a field for {@link #object(Field...)}
   */
  static Field field(String name, String value) {
    return new Field(name, value);
  }

  /**
   * Renders a string field.
   *
   * @param name field name
   * @param value text, or null for JSON null
   * @return a field for {@link #object(Field...)}
   */
  static Field text(String name, String value) {
    return field(name, value == null ? "null" : quote(value));
  }

  /**
   * Renders an integer field.
   *
   * @param name field name
   * @param value value
   * @return a field for {@link #object(Field...)}
   */
  static Field number(String name, long value) {
    return field(name, Long.toString(value));
  }

  /**
   * Renders a boolean field.
   *
   * @param name field name
   * @param value value
   * @return a field for {@link #object(Field...)}
   */
  static Field flag(String name, boolean value) {
    return field(name, Boolean.toString(value));
  }

  /**
   * Renders a JSON object from fields in the given order.
   *
   * @param fields fields to render
   * @return the rendered object
   */
  static String object(Field... fields) {
    var parts = new String[fields.length];
    for (int i = 0; i < fields.length; i++) {
      parts[i] = quote(fields[i].name()) + ":" + fields[i].value();
    }
    return "{" + String.join(",", parts) + "}";
  }

  /**
   * Renders an array from already rendered values.
   *
   * @param values rendered values
   * @return the rendered array
   */
  static String array(Collection<String> values) {
    return "[" + String.join(",", values) + "]";
  }

  /**
   * Renders a string as a JSON string literal, escaping control characters.
   *
   * @param value text to escape
   * @return the quoted literal
   */
  static String quote(String value) {
    var out = new StringBuilder(value.length() + 2);
    out.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    return out.append('"').toString();
  }

  /**
   * Renders a string map as a JSON object with sorted keys for deterministic output.
   *
   * @param values map to render
   * @return the rendered object
   */
  static String stringMap(Map<String, String> values) {
    var fields = new ArrayList<Field>();
    values.keySet().stream().sorted().forEach(key -> fields.add(text(key, values.get(key))));
    return object(fields.toArray(Field[]::new));
  }

  /** A named, already rendered JSON value. */
  record Field(String name, String value) {}
}
