package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCounted;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Fuzzes the HTTP/1 request decoder and the absolute-form request-target conversion. The decoder
 * must never throw past the connection's exception handler and must release every decoded buffer;
 * {@code originForm} may only reject a target with {@link IllegalArgumentException}. Regression
 * mode replays the committed seed corpus; fuzzing mode uses a fixed seed and bounded runs.
 */
class HttpParsersFuzzTest {
  @FuzzTest(maxDuration = "30s")
  void fuzzHttpParsers(FuzzedDataProvider data) {
    var wireLength = data.consumeInt(0, 4096);
    var wire = data.consumeBytes(wireLength);
    var target = data.consumeString(128);
    var host = data.consumeBoolean() ? data.consumeString(64) : null;
    var tail = data.consumeRemainingAsBytes();

    var all = Arrays.copyOf(wire, wire.length + tail.length);
    System.arraycopy(tail, 0, all, wire.length, tail.length);
    checkDecoder(all);
    checkOriginForm(target, host);
  }

  private static void checkDecoder(byte[] wire) {
    // A real connection handles decoder failures in exceptionCaught; the tail handler stands in for
    // it so that only a failure which escapes that boundary is a finding.
    var caught = new AtomicReference<Throwable>();
    var channel =
        new EmbeddedChannel(
            new RequestDecoder(NettyServer.decoderConfig()),
            new ChannelInboundHandlerAdapter() {
              @Override
              public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
                caught.set(cause);
              }
            });
    try {
      channel.writeInbound(Unpooled.wrappedBuffer(wire));
      Throwable failure = caught.get();
      if (failure != null && !(failure instanceof DecoderException)) {
        throw new AssertionError("The request decoder reported an unexpected failure", failure);
      }
      Object message;
      while ((message = channel.readInbound()) != null) {
        // Messages that are not reference counted hold no buffer. The empty last-content singleton
        // is intentionally unreleasable; any other still-retained message is a leak.
        if (message instanceof ReferenceCounted counted
            && message != LastHttpContent.EMPTY_LAST_CONTENT
            && !counted.release()) {
          throw new AssertionError("A decoded buffer was not released");
        }
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void checkOriginForm(String target, String host) {
    try {
      assertThat(RequestTargets.originForm(target, host)).isNotNull();
    } catch (IllegalArgumentException rejected) {
      // An unsupported scheme, authority or fragment is a documented rejection.
    } catch (Throwable unexpected) {
      throw new AssertionError("Unexpected failure while converting a request target", unexpected);
    }
  }
}
