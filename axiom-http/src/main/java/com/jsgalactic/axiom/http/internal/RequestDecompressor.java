package com.jsgalactic.axiom.http.internal;

import io.netty.buffer.ByteBuf;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decodes one gzip or deflate request body as its wire bytes arrive, without ever emitting more
 * than the caller accepts. The caller owns the decoded byte limit: it refuses a chunk when the body
 * would grow past it, and this decoder stops at once. Only a small fixed scratch buffer and a
 * bounded gzip header are buffered, so a compression bomb cannot make the listener allocate a large
 * decoded array before the limit is checked. Owned by the channel's event loop.
 */
final class RequestDecompressor implements AutoCloseable {
  /** Receives decoded bytes; false when the caller rejected them because a limit was exceeded. */
  interface Sink {
    boolean accept(byte[] bytes, int offset, int length);
  }

  /** A truncated or malformed compressed body. */
  static final class Malformed extends Exception {
    private static final long serialVersionUID = 1L;

    Malformed() {
      super(null, null, false, false);
    }
  }

  private static final int SCRATCH = 8192;
  private static final int MAX_HEADER = 64 * 1024 + 16;

  private static final int HEADER = 0;
  private static final int INFLATE = 1;
  private static final int TRAILER = 2;
  private static final int DONE = 3;
  private static final int FAILED = 4;

  private final boolean gzip;
  private final Inflater inflater;
  private final byte[] scratch = new byte[SCRATCH];
  private final byte[] trailer = new byte[8];
  private final CRC32 crc = new CRC32();
  private byte[] header = new byte[10];
  private int headerLength;
  private int trailerLength;
  private long decoded;
  private int state;
  private boolean closed;

  RequestDecompressor(String coding) {
    gzip = coding.equals("gzip");
    // A gzip member wraps raw DEFLATE; zlib's "deflate" content coding includes the zlib wrapper.
    inflater = new Inflater(gzip);
    state = gzip ? HEADER : INFLATE;
  }

  /** The coding this decoder accepts, from the listener's fixed set. */
  String coding() {
    return gzip ? "gzip" : "deflate";
  }

  /**
   * Feeds the readable bytes of one network buffer, emitting decoded chunks to {@code sink}.
   * Returns false when the sink refused a chunk; the caller then answers the limit error and
   * discards the rest of the body.
   */
  boolean decode(ByteBuf content, Sink sink) throws Malformed {
    if (state == FAILED || state == DONE) {
      throw new Malformed();
    }
    byte[] wire = new byte[content.readableBytes()];
    content.getBytes(content.readerIndex(), wire);
    if (state == HEADER) {
      // Header bytes already include every byte of this buffer; feed only what follows the header.
      appendHeader(wire);
      int end = headerEnd();
      if (end < 0) {
        return true;
      }
      byte[] rest = Arrays.copyOfRange(header, end, headerLength);
      header = null;
      state = INFLATE;
      return consume(rest, sink);
    }
    return consume(wire, sink);
  }

  /**
   * Checks that the stream ended exactly at the end of one coding, including the gzip trailer. Call
   * once on the last content; false means the body was truncated or had extra bytes.
   */
  boolean finish() {
    if (state == FAILED) {
      return false;
    }
    if (state == HEADER) {
      return false;
    }
    if (state == INFLATE) {
      try {
        if (inflater.inflate(scratch) > 0 || !inflater.finished()) {
          return false;
        }
      } catch (DataFormatException malformed) {
        return false;
      }
      if (gzip) {
        return false; // The eight trailer bytes have not arrived.
      }
      state = DONE;
    }
    if (state == TRAILER) {
      return false;
    }
    return state == DONE;
  }

  @Override
  public void close() {
    if (!closed) {
      closed = true;
      inflater.end();
      header = null;
    }
  }

  private boolean consume(byte[] input, Sink sink) throws Malformed {
    int offset = 0;
    while (offset < input.length) {
      if (state == INFLATE) {
        int fed = Math.min(input.length - offset, SCRATCH);
        inflater.setInput(input, offset, fed);
        while (true) {
          int produced;
          try {
            produced = inflater.inflate(scratch);
          } catch (DataFormatException malformed) {
            fail();
            throw new Malformed();
          }
          if (produced > 0) {
            crc.update(scratch, 0, produced);
            decoded += produced;
            if (!sink.accept(scratch, 0, produced)) {
              fail();
              return false;
            }
          }
          if (inflater.finished()) {
            int remaining = inflater.getRemaining();
            if (gzip) {
              // Re-read the bytes after the deflate stream as the gzip trailer.
              offset += fed - remaining;
              state = TRAILER;
            } else {
              // One zlib stream is one coding; anything after it is not decoded.
              offset = input.length;
              state = DONE;
            }
            break;
          }
          if (inflater.needsInput()) {
            offset += fed;
            break;
          }
          if (inflater.needsDictionary() || produced == 0) {
            fail();
            throw new Malformed();
          }
        }
      } else if (state == TRAILER) {
        int count = Math.min(8 - trailerLength, input.length - offset);
        System.arraycopy(input, offset, trailer, trailerLength, count);
        trailerLength += count;
        offset += count;
        if (trailerLength == 8) {
          if ((crc.getValue() & 0xffffffffL) != littleEndian(0)
              || (decoded & 0xffffffffL) != littleEndian(4)) {
            fail();
            throw new Malformed();
          }
          state = DONE;
        }
      } else {
        fail();
        throw new Malformed();
      }
    }
    return true;
  }

  private void appendHeader(byte[] wire) throws Malformed {
    long size = (long) headerLength + wire.length;
    if (size > MAX_HEADER) {
      fail();
      throw new Malformed();
    }
    if (size > header.length) {
      header =
          Arrays.copyOf(header, (int) Math.min(MAX_HEADER, Math.max(size, 2L * header.length)));
    }
    System.arraycopy(wire, 0, header, headerLength, wire.length);
    headerLength += wire.length;
  }

  /** Returns the length of a complete gzip header, or -1 when more bytes are needed. */
  private int headerEnd() throws Malformed {
    if (headerLength < 10) {
      return -1;
    }
    if ((header[0] & 0xff) != 0x1f || (header[1] & 0xff) != 0x8b || (header[2] & 0xff) != 8) {
      fail();
      throw new Malformed();
    }
    if ((header[3] & 0xe0) != 0) {
      fail();
      throw new Malformed();
    }
    int flags = header[3] & 0xff;
    int end = 10;
    if ((flags & 4) != 0) { // FEXTRA
      if (headerLength < 12) {
        return -1;
      }
      end = 12 + ((header[10] & 0xff) | ((header[11] & 0xff) << 8));
    }
    if ((flags & 8) != 0) { // FNAME
      int zero = zeroTerminated(end);
      if (zero < 0) {
        return -1;
      }
      end = zero + 1;
    }
    if ((flags & 16) != 0) { // FCOMMENT
      int zero = zeroTerminated(end);
      if (zero < 0) {
        return -1;
      }
      end = zero + 1;
    }
    if ((flags & 2) != 0) { // FHCRC
      end += 2;
    }
    if (end > MAX_HEADER) {
      fail();
      throw new Malformed();
    }
    return end <= headerLength ? end : -1;
  }

  private int zeroTerminated(int from) {
    for (int i = from; i < headerLength; i++) {
      if (header[i] == 0) {
        return i;
      }
    }
    return -1;
  }

  private long littleEndian(int offset) {
    return (trailer[offset] & 0xffL)
        | ((trailer[offset + 1] & 0xffL) << 8)
        | ((trailer[offset + 2] & 0xffL) << 16)
        | ((trailer[offset + 3] & 0xffL) << 24);
  }

  private void fail() {
    state = FAILED;
  }
}
