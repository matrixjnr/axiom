package com.jsgalactic.axiom.json.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import com.jsgalactic.axiom.error.DecodeException;
import java.util.Arrays;
import java.util.Map;

/**
 * Fuzzes the strict JSON decoder with both an untyped map and a small record. A decoded value must
 * be usable and bounded by the input; only {@link DecodeException} may escape for malformed
 * content. The input is capped so that a fuzz case cannot turn a decoder limit into an unbounded
 * allocation.
 */
class JacksonBodyCodecFuzzTest {
  private static final int MAX_INPUT = 8192;

  record Item(String name, int quantity) {}

  private final JacksonBodyCodec codec = new JacksonBodyCodec();

  @FuzzTest(maxDuration = "30s")
  void fuzzJsonDecode(FuzzedDataProvider data) {
    var asMap = data.consumeBoolean();
    var content = data.consumeRemainingAsBytes();
    var bounded = content.length > MAX_INPUT ? Arrays.copyOf(content, MAX_INPUT) : content;
    try {
      Object value = asMap ? codec.decode(bounded, Map.class) : codec.decode(bounded, Item.class);
      assertThat(value).isNotNull();
      assertThat(bounded(value, bounded.length)).isTrue();
    } catch (DecodeException rejected) {
      // Every client-facing JSON failure has a fixed, input-free code.
    } catch (Throwable unexpected) {
      throw new AssertionError("JSON decoding leaked an unexpected failure", unexpected);
    }
  }

  private static boolean bounded(Object value, int inputLength) {
    if (value instanceof Map<?, ?> map) {
      return map.size() <= inputLength;
    }
    var item = (Item) value;
    return item.name().length() <= inputLength;
  }
}
