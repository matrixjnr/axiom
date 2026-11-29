package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;

/** The bounded request decoder across chunk boundaries, headers and malformed input. */
class RequestDecompressorTest {
  private static byte[] gzip(byte[] bytes) throws Exception {
    var out = new ByteArrayOutputStream();
    try (var stream = new GZIPOutputStream(out)) {
      stream.write(bytes);
    }
    return out.toByteArray();
  }

  /** A gzip member with an FNAME field, which the header parser must skip. */
  private static byte[] namedGzip(byte[] bytes) throws Exception {
    var deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
    try {
      deflater.setInput(bytes);
      deflater.finish();
      var deflated = new ByteArrayOutputStream();
      var piece = new byte[64];
      for (int count; (count = deflater.deflate(piece)) > 0; ) {
        deflated.write(piece, 0, count);
      }
      var header = new byte[] {0x1f, (byte) 0x8b, 8, 8, 0, 0, 0, 0, 0, (byte) 0xff};
      var name = "payload.txt\0".getBytes(StandardCharsets.US_ASCII);
      var crc = new CRC32();
      crc.update(bytes);
      var out = new ByteArrayOutputStream();
      out.write(header);
      out.write(name);
      out.write(deflated.toByteArray());
      for (int shift = 0; shift < 32; shift += 8) {
        out.write((int) ((crc.getValue() >>> shift) & 0xff));
      }
      for (int shift = 0; shift < 32; shift += 8) {
        out.write((bytes.length >>> shift) & 0xff);
      }
      return out.toByteArray();
    } finally {
      deflater.end();
    }
  }

  private static byte[] decode(String coding, byte[] compressed, int chunk) throws Exception {
    try (var decoder = new RequestDecompressor(coding)) {
      var out = new ByteArrayOutputStream();
      RequestDecompressor.Sink sink =
          (bytes, offset, length) -> {
            out.write(bytes, offset, length);
            return true;
          };
      for (int i = 0; i < compressed.length; i += chunk) {
        var part = Arrays.copyOfRange(compressed, i, Math.min(i + chunk, compressed.length));
        var buffer = Unpooled.wrappedBuffer(part);
        try {
          assertThat(decoder.decode(buffer, sink)).isTrue();
        } finally {
          buffer.release();
        }
      }
      assertThat(decoder.finish()).isTrue();
      return out.toByteArray();
    }
  }

  @Test
  void decodesGzipAndDeflateOneByteAtATime() throws Exception {
    var text = "bounded decoding ".repeat(50).getBytes(StandardCharsets.UTF_8);
    for (int chunk : new int[] {1, 3, 8192}) {
      assertThat(decode("gzip", gzip(text), chunk)).isEqualTo(text);
      var deflated = new ByteArrayOutputStream();
      try (var stream = new DeflaterOutputStream(deflated)) {
        stream.write(text);
      }
      assertThat(decode("deflate", deflated.toByteArray(), chunk)).isEqualTo(text);
    }
  }

  @Test
  void skipsOptionalGzipHeaderFields() throws Exception {
    var text = "hello with a name".getBytes(StandardCharsets.UTF_8);
    var member = namedGzip(text);
    try (var stream = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(member))) {
      assertThat(stream.readAllBytes()).isEqualTo(text);
    }
    assertThat(decode("gzip", member, 1)).isEqualTo(text);
  }

  @Test
  void stopsAsSoonAsTheCallerRefusesMoreDecodedBytes() throws Exception {
    var text = "x".repeat(4096).getBytes(StandardCharsets.UTF_8);
    var compressed = gzip(text);
    try (var decoder = new RequestDecompressor("gzip")) {
      var emitted = new int[1];
      RequestDecompressor.Sink limited =
          (bytes, offset, length) -> {
            emitted[0] += length;
            return emitted[0] <= 32;
          };
      var buffer = Unpooled.wrappedBuffer(compressed);
      try {
        assertThat(decoder.decode(buffer, limited)).isFalse();
      } finally {
        buffer.release();
      }
      assertThat(emitted[0]).isEqualTo(text.length);
    }
  }

  @Test
  void rejectsTruncatedStreamsAndBrokenChecksums() throws Exception {
    var compressed = gzip("hello".getBytes(StandardCharsets.UTF_8));
    try (var decoder = new RequestDecompressor("gzip")) {
      var buffer = Unpooled.wrappedBuffer(Arrays.copyOf(compressed, compressed.length - 4));
      try {
        decoder.decode(buffer, (bytes, offset, length) -> true);
        assertThat(decoder.finish()).isFalse();
      } finally {
        buffer.release();
      }
    }
    var broken = compressed.clone();
    broken[broken.length - 8] ^= 1;
    assertThatThrownBy(() -> decode("gzip", broken, 8192))
        .isInstanceOf(RequestDecompressor.Malformed.class);
  }
}
