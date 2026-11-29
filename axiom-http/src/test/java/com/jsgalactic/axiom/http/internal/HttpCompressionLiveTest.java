package com.jsgalactic.axiom.http.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.jsgalactic.axiom.http.HttpPreconditions;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.http.StaticFiles;
import com.jsgalactic.axiom.lifecycle.ListenerOptions;
import com.jsgalactic.axiom.lifecycle.Server;
import com.jsgalactic.axiom.websocket.WebSocketHandler;
import com.jsgalactic.axiom.websocket.WebSocketMessage;
import com.jsgalactic.axiom.websocket.WebSocketSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compression over real sockets. Every client reads the wire bytes without help from HttpClient.
 */
@Tag("integration")
class HttpCompressionLiveTest {
  @TempDir Path directory;

  private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);
  private static final String TEXT = "hello compression";
  private static final String BODY = "compressible response body. ".repeat(100);
  private static final String LEVEL_BODY =
      "the quick brown fox jumps over the lazy dog. ".repeat(500);

  private static Server compressed(Fixture fixture) throws IOException {
    return compressed(fixture, 6);
  }

  private static Server compressed(Fixture fixture, int level) throws IOException {
    var server =
        (NettyServer)
            fixture.app.listen(
                LOOPBACK,
                ListenerOptions.builder().compression(true).compressionLevel(level).build());
    fixture.servers.add(server);
    return server;
  }

  private static byte[] gzip(byte[] bytes) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var stream = new GZIPOutputStream(out)) {
      stream.write(bytes);
    }
    return out.toByteArray();
  }

  private static byte[] deflate(byte[] bytes) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var stream = new DeflaterOutputStream(out)) {
      stream.write(bytes);
    }
    return out.toByteArray();
  }

  private static byte[] ungzip(byte[] bytes) throws IOException {
    try (var stream = new GZIPInputStream(new java.io.ByteArrayInputStream(bytes))) {
      return stream.readAllBytes();
    }
  }

  private static byte[] undeflate(byte[] bytes) throws IOException {
    try (var stream = new InflaterInputStream(new java.io.ByteArrayInputStream(bytes))) {
      return stream.readAllBytes();
    }
  }

  private static void post(Wire wire, String headers, byte[] body) throws IOException {
    wire.write(
        "POST /echo HTTP/1.1\r\nHost: a\r\nContent-Length: "
            + body.length
            + "\r\n"
            + headers
            + "\r\n");
    wire.socket.getOutputStream().write(body);
    wire.socket.getOutputStream().flush();
  }

  @Test
  void decodesGzipAndDeflateRequestBodiesBeforeTheHandlerRuns() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.post(
          "/echo",
          ctx -> {
            var body = ctx.request().body();
            return body.length() + ":" + new String(body.bytes(), StandardCharsets.UTF_8);
          });
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        post(wire, "Content-Encoding: gzip\r\n", gzip(TEXT.getBytes(StandardCharsets.UTF_8)));
        assertThat(wire.read(false).text()).isEqualTo(TEXT.length() + ":" + TEXT);
      }
      try (var wire = new Wire(server)) {
        post(wire, "Content-Encoding: deflate\r\n", deflate(TEXT.getBytes(StandardCharsets.UTF_8)));
        assertThat(wire.read(false).text()).isEqualTo(TEXT.length() + ":" + TEXT);
      }
    }
  }

  @Test
  void acceptsGzipTransferCodingBeforeChunkedWhenEnabled() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.post(
          "/echo", ctx -> new String(ctx.request().body().bytes(), StandardCharsets.UTF_8));
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        var compressed = gzip(TEXT.getBytes(StandardCharsets.UTF_8));
        wire.write("POST /echo HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: gzip, chunked\r\n\r\n");
        wire.write(Integer.toHexString(compressed.length) + "\r\n");
        wire.socket.getOutputStream().write(compressed);
        wire.write("\r\n0\r\n\r\n");
        assertThat(wire.read(false).text()).isEqualTo(TEXT);
      }
    }
  }

  @Test
  void compressesResponsesWithCorrectHeadersAndRoundTrips() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.get("/big", ctx -> BODY);
      fixture.app.get("/small", ctx -> "tiny");
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.headers())
            .containsEntry("content-encoding", "gzip")
            .containsEntry("vary", "Accept-Encoding")
            .containsEntry("content-type", "text/plain; charset=utf-8");
        assertThat(Integer.parseInt(reply.headers().get("content-length")))
            .isEqualTo(reply.body().length);
        assertThat(new String(ungzip(reply.body()), StandardCharsets.UTF_8)).isEqualTo(BODY);
      }
      try (var wire = new Wire(server)) {
        wire.write(
            "GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip;q=0, deflate;q=0.7\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.headers()).containsEntry("content-encoding", "deflate");
        assertThat(new String(undeflate(reply.body()), StandardCharsets.UTF_8)).isEqualTo(BODY);
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: *;q=0, gzip;q=0.4\r\n\r\n");
        assertThat(wire.read(false).headers()).containsEntry("content-encoding", "gzip");
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: br\r\n\r\n");
        assertThat(wire.read(false).headers()).doesNotContainKey("content-encoding");
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.headers()).doesNotContainKey("content-encoding").doesNotContainKey("vary");
        assertThat(reply.text()).isEqualTo(BODY);
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /small HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.headers()).doesNotContainKey("content-encoding");
        assertThat(reply.text()).isEqualTo("tiny");
      }
    }
  }

  @Test
  void rejectsUnsupportedAndMultipleRequestCodingsWithOpaqueProblems() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.post("/echo", ctx -> "handler ran");
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        post(wire, "Content-Encoding: br\r\n", "payload".getBytes(StandardCharsets.UTF_8));
        var reply = wire.read(false);
        assertThat(reply.status()).isEqualTo(415);
        assertThat(reply.text()).contains("unsupported_media_type");
      }
      try (var wire = new Wire(server)) {
        post(
            wire,
            "Content-Encoding: gzip, deflate\r\n",
            gzip("payload".getBytes(StandardCharsets.UTF_8)));
        assertThat(wire.read(false).status()).isEqualTo(415);
      }
      try (var wire = new Wire(server)) {
        post(
            wire,
            "Content-Encoding: gzip\r\nContent-Encoding: gzip\r\n",
            gzip("payload".getBytes(StandardCharsets.UTF_8)));
        assertThat(wire.read(false).status()).isEqualTo(415);
      }
      try (var wire = new Wire(server)) {
        wire.write(
            "POST /echo HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: br, chunked\r\n\r\n"
                + "1\r\nx\r\n0\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.status()).isEqualTo(501);
        assertThat(reply.text()).doesNotContain("handler ran");
      }
    }
  }

  @Test
  void rejectsABodyWhoseDecodedLengthExceedsTheLimit() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.maxRequestBody(1024);
      fixture.app.post("/echo", ctx -> "handler ran");
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        post(
            wire,
            "Content-Encoding: gzip\r\n",
            gzip("x".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8)));
        var reply = wire.read(false);
        assertThat(reply.status()).isEqualTo(413);
        assertThat(reply.text()).contains("content_too_large").doesNotContain("handler ran");
      }
      assertThat(((NettyServer) server).bodyBytesInFlight()).isZero();
    }
  }

  @Test
  void leavesHeadRangeStreamAndWebSocketResponsesAlone() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.use(HttpPreconditions.conditional());
      fixture.app.get("/big", ctx -> Response.of(200, BODY).withHeader("ETag", "\"v1\""));
      fixture.app.get("/stream", ctx -> Response.stream(200, "text/plain", out -> out.write(BODY)));
      fixture.app.webSocket(
          "/ws",
          new WebSocketHandler() {
            @Override
            public void onMessage(WebSocketSession session, WebSocketMessage message) {
              session.send(message);
            }
          });
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        wire.write("HEAD /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(true);
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.headers())
            .doesNotContainKey("content-encoding")
            .containsEntry("content-length", Integer.toString(BODY.length()));
      }
      try (var wire = new Wire(server)) {
        wire.write(
            "GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\nRange: bytes=0-9\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.status()).isEqualTo(206);
        assertThat(reply.headers())
            .doesNotContainKey("content-encoding")
            .containsEntry("content-range", "bytes 0-9/" + BODY.length());
        assertThat(reply.text()).isEqualTo(BODY.substring(0, 10));
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /stream HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var head = wire.head();
        assertThat(head.status()).isEqualTo(200);
        assertThat(head.headers())
            .doesNotContainKey("content-encoding")
            .containsEntry("Transfer-Encoding", "chunked");
        assertThat(new String(wire.chunkedBody(), StandardCharsets.UTF_8)).isEqualTo(BODY);
      }
      try (var wire = new WebSocketWire(server)) {
        var handshake = wire.handshake("/ws", "Accept-Encoding: gzip\r\n");
        assertThat(handshake.get(":status")).isEqualTo("101");
        assertThat(handshake).doesNotContainKey("content-encoding");
        wire.frame(true, 1, "hello".getBytes(StandardCharsets.UTF_8));
        assertThat(wire.read().text()).isEqualTo("hello");
      }
    }
  }

  @Test
  void compressesKnownLengthStreamsWithCorrectFraming() throws Exception {
    Files.writeString(directory.resolve("big.txt"), LEVEL_BODY, StandardCharsets.UTF_8);
    try (var fixture = new Fixture()) {
      var probe = new Probe();
      fixture.app.metrics(probe);
      fixture.app.use(HttpPreconditions.conditional());
      fixture.app.get("/assets/*path", StaticFiles.directory(directory).build());
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        wire.write("GET /assets/big.txt HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var head = wire.head();
        assertThat(head.status()).isEqualTo(200);
        assertThat(head.headers())
            .containsEntry("content-encoding", "gzip")
            .containsEntry("vary", "Accept-Encoding")
            .containsEntry("transfer-encoding", "chunked");
        byte[] compressed = wire.chunkedBody();
        assertThat(new String(ungzip(compressed), StandardCharsets.UTF_8)).isEqualTo(LEVEL_BODY);
        assertThat(compressed.length).isLessThan(LEVEL_BODY.length());
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /assets/big.txt HTTP/1.1\r\nHost: a\r\nAccept-Encoding: deflate\r\n\r\n");
        assertThat(wire.head().headers()).containsEntry("content-encoding", "deflate");
        assertThat(new String(undeflate(wire.chunkedBody()), StandardCharsets.UTF_8))
            .isEqualTo(LEVEL_BODY);
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /assets/big.txt HTTP/1.1\r\nHost: a\r\n\r\n");
        assertThat(wire.head().headers()).doesNotContainKey("content-encoding");
        assertThat(new String(wire.chunkedBody(), StandardCharsets.UTF_8)).isEqualTo(LEVEL_BODY);
      }
      try (var wire = new Wire(server)) {
        wire.write(
            "GET /assets/big.txt HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n"
                + "Range: bytes=0-9\r\n\r\n");
        var head = wire.head();
        assertThat(head.status()).isEqualTo(206);
        assertThat(head.headers()).doesNotContainKey("content-encoding");
        assertThat(new String(wire.chunkedBody(), StandardCharsets.UTF_8))
            .isEqualTo(LEVEL_BODY.substring(0, 10));
      }
      probe.await(
          value -> value > 0,
          ListenerMetrics.COMPRESSION_RESPONSES,
          "listener",
          "default",
          "coding",
          "gzip",
          "outcome",
          "compressed");
    }
  }

  @Test
  void usesTheConfiguredDeflaterLevelForResponses() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.get("/big", ctx -> LEVEL_BODY);
      var fastest = compressed(fixture, 1);
      var smallest = compressed(fixture, ListenerOptions.MAX_COMPRESSION_LEVEL);
      int fastSize;
      int smallSize;
      try (var wire = new Wire(fastest)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(new String(ungzip(reply.body()), StandardCharsets.UTF_8)).isEqualTo(LEVEL_BODY);
        fastSize = reply.body().length;
      }
      try (var wire = new Wire(smallest)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(new String(ungzip(reply.body()), StandardCharsets.UTF_8)).isEqualTo(LEVEL_BODY);
        smallSize = reply.body().length;
      }
      assertThat(smallSize).isLessThan(fastSize);
    }
  }

  @Test
  void recordsCompressionBytesResponsesAndTimeSeries() throws Exception {
    try (var fixture = new Fixture()) {
      var probe = new Probe();
      fixture.app.metrics(probe);
      fixture.app.post(
          "/echo", ctx -> new String(ctx.request().body().bytes(), StandardCharsets.UTF_8));
      fixture.app.get("/big", ctx -> BODY);
      var server = compressed(fixture);
      try (var wire = new Wire(server)) {
        post(wire, "Content-Encoding: gzip\r\n", gzip(TEXT.getBytes(StandardCharsets.UTF_8)));
        assertThat(wire.read(false).text()).isEqualTo(TEXT);
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(new String(ungzip(reply.body()), StandardCharsets.UTF_8)).isEqualTo(BODY);
      }
      probe.await(
          value -> value > 0,
          ListenerMetrics.COMPRESSION_RESPONSES,
          "listener",
          "default",
          "coding",
          "gzip",
          "outcome",
          "compressed");
      assertThat(
              probe.value(
                  ListenerMetrics.COMPRESSION_BYTES,
                  "listener",
                  "default",
                  "coding",
                  "gzip",
                  "form",
                  "wire"))
          .isPositive();
      assertThat(
              probe.value(
                  ListenerMetrics.COMPRESSION_BYTES,
                  "listener",
                  "default",
                  "coding",
                  "gzip",
                  "form",
                  "representation"))
          .isPositive();
      assertThat(probe.tagValues())
          .contains(
              ListenerMetrics.COMPRESSION_TIME + ":coding=gzip",
              ListenerMetrics.COMPRESSION_TIME + ":direction=in",
              ListenerMetrics.COMPRESSION_TIME + ":direction=out",
              ListenerMetrics.COMPRESSION_BYTES + ":form=wire",
              ListenerMetrics.COMPRESSION_BYTES + ":form=representation");
    }
  }

  @Test
  void withoutOptingInTheWireBehaviorIsUnchanged() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.app.maxRequestBody(8192);
      fixture.app.post("/echo", ctx -> Integer.toString(ctx.request().body().length()));
      fixture.app.get("/big", ctx -> BODY);
      var server = fixture.listen();
      try (var wire = new Wire(server)) {
        // The handler still sees the compressed bytes; no decoder is installed by default.
        var compressed = gzip(TEXT.getBytes(StandardCharsets.UTF_8));
        post(wire, "Content-Encoding: gzip\r\n", compressed);
        assertThat(wire.read(false).text()).isEqualTo(Integer.toString(compressed.length));
      }
      try (var wire = new Wire(server)) {
        wire.write("GET /big HTTP/1.1\r\nHost: a\r\nAccept-Encoding: gzip\r\n\r\n");
        var reply = wire.read(false);
        assertThat(reply.headers()).doesNotContainKey("content-encoding");
        assertThat(reply.text()).isEqualTo(BODY);
      }
      try (var wire = new Wire(server)) {
        var compressed = gzip(TEXT.getBytes(StandardCharsets.UTF_8));
        wire.write("POST /echo HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: gzip, chunked\r\n\r\n");
        wire.write(Integer.toHexString(compressed.length) + "\r\n");
        wire.socket.getOutputStream().write(compressed);
        wire.write("\r\n0\r\n\r\n");
        assertThat(wire.read(false).status()).isEqualTo(501);
      }
    }
  }
}
