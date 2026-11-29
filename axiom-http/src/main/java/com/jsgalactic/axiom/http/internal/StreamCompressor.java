package com.jsgalactic.axiom.http.internal;

import java.io.ByteArrayOutputStream;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Streaming deflater for a response whose representation length is known. Each write is flushed
 * with {@link Deflater#SYNC_FLUSH} so a client receives bytes before the body ends; the only
 * buffered state is one piece and the deflater's own window. {@link #finish()} emits the final
 * block and, for gzip, the CRC and length trailer. Created and used on the handler thread; the
 * caller hands each produced piece to the channel writer.
 */
final class StreamCompressor {
  private static final byte[] GZIP_HEADER = {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, (byte) 0xff};
  private static final int SCRATCH = 4096;

  private final boolean gzip;
  private final Deflater deflater;
  private final CRC32 crc = new CRC32();
  private final byte[] scratch = new byte[SCRATCH];
  private boolean header;
  private boolean finished;
  private long size;
  private long emitted;

  StreamCompressor(String coding, int level) {
    gzip = coding.equals("gzip");
    // gzip wraps raw DEFLATE; the deflate content coding carries the RFC 1950 zlib wrapper.
    deflater = new Deflater(level, gzip);
  }

  /** Compresses one piece of uncompressed bytes; the returned bytes may be empty. */
  byte[] write(byte[] bytes, int offset, int length) {
    if (finished) {
      throw new IllegalStateException("The compressed stream has been finished");
    }
    if (length == 0) {
      return new byte[0];
    }
    if (gzip) {
      crc.update(bytes, offset, length);
    }
    size += length;
    deflater.setInput(bytes, offset, length);
    var out = new ByteArrayOutputStream(length + 1024);
    header(out);
    drain(out, Deflater.SYNC_FLUSH);
    byte[] result = out.toByteArray();
    emitted += result.length;
    return result;
  }

  /** Emits the final deflate block and, for gzip, its trailer. Call once after the last write. */
  byte[] finish() {
    if (finished) {
      throw new IllegalStateException("The compressed stream has been finished");
    }
    finished = true;
    var out = new ByteArrayOutputStream(SCRATCH + 32);
    header(out);
    deflater.finish();
    while (!deflater.finished()) {
      int count = deflater.deflate(scratch, 0, scratch.length);
      if (count == 0) {
        break;
      }
      out.write(scratch, 0, count);
    }
    if (gzip) {
      littleEndian(out, crc.getValue());
      littleEndian(out, size);
    }
    byte[] result = out.toByteArray();
    emitted += result.length;
    return result;
  }

  /** Wire bytes produced so far, including gzip framing. */
  long bytesWritten() {
    return emitted;
  }

  /** Frees the deflater's native state; idempotent. */
  void close() {
    deflater.end();
  }

  private void header(ByteArrayOutputStream out) {
    if (gzip && !header) {
      out.write(GZIP_HEADER, 0, GZIP_HEADER.length);
      header = true;
    }
  }

  private void drain(ByteArrayOutputStream out, int flush) {
    while (!deflater.needsInput()) {
      int count = deflater.deflate(scratch, 0, scratch.length, flush);
      if (count == 0) {
        break;
      }
      out.write(scratch, 0, count);
    }
  }

  private static void littleEndian(ByteArrayOutputStream out, long value) {
    for (int i = 0; i < 4; i++) {
      out.write((int) (value >>> (8 * i)) & 0xff);
    }
  }
}
