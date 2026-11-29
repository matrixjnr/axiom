package com.jsgalactic.axiom.http.internal;

import com.jsgalactic.axiom.observability.Metrics;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Measurements of one listener that exist before, or without, admission: connections accepted and
 * turned away, bytes on the wire and the answers the listener gave itself (for example 400, 413 or
 * 431) without running a handler. Every series carries the listener's configured name, so listeners
 * that share an application can be told apart. Other tags are {@code direction}, {@code reason} and
 * {@code status}, which take values from fixed sets in the code, never anything a client sent.
 * Instruments are looked up once and kept; a failing {@link Metrics} implementation never fails a
 * connection: the first failure is logged and the measurement dropped.
 */
final class ListenerMetrics {
  static final String ACCEPTED = "axiom.http.connections.accepted";
  static final String REJECTED = "axiom.http.connections.rejected";
  static final String BYTES = "axiom.http.listener.bytes";
  static final String ANSWERS = "axiom.http.listener.answers";
  static final String WEB_SOCKET_CONNECTIONS = "axiom.websocket.connections";
  static final String WEB_SOCKET_FRAMES = "axiom.websocket.frames";
  static final String COMPRESSION_BYTES = "axiom.http.compression.bytes";
  static final String COMPRESSION_TIME = "axiom.http.compression.time";
  static final String COMPRESSION_RESPONSES = "axiom.http.compression.responses";

  /** The two codings in {@code HttpConnection.CODINGS}, in the same fixed order. */
  private enum Coding {
    GZIP("gzip"),
    DEFLATE("deflate");
    private final String tag;

    Coding(String tag) {
      this.tag = tag;
    }
  }

  /** Whether a compression series counts wire bytes or the application's representation bytes. */
  private enum Form {
    WIRE("wire"),
    REPRESENTATION("representation");
    private final String tag;

    Form(String tag) {
      this.tag = tag;
    }
  }

  /** Whether a compressed response was written or the body was left verbatim. */
  private enum Outcome {
    COMPRESSED("compressed"),
    SKIPPED("skipped");
    private final String tag;

    Outcome(String tag) {
      this.tag = tag;
    }
  }

  /** The outcome of one WebSocket connection; the value comes from this fixed set. */
  enum WebSocketOutcome {
    OPENED("opened"),
    CLOSED("closed"),
    REFUSED("refused");
    private final String tag;

    WebSocketOutcome(String tag) {
      this.tag = tag;
    }
  }

  /** Why an accepted socket was closed at once. */
  enum Refusal {
    LIMIT("limit"),
    SHUTDOWN("shutdown");
    private final String tag;

    Refusal(String tag) {
      this.tag = tag;
    }
  }

  /** Records nothing. */
  static final ListenerMetrics DISABLED = new ListenerMetrics(Metrics.NOOP, "default");

  private static final System.Logger LOG = System.getLogger(ListenerMetrics.class.getName());

  private final Metrics metrics;
  private final String listener;
  private final boolean enabled;
  private final AtomicBoolean reported = new AtomicBoolean();
  private final ConcurrentHashMap<Integer, Metrics.Counter> answers = new ConcurrentHashMap<>();
  private final Metrics.Counter accepted;
  private final Metrics.Counter[] refused = new Metrics.Counter[Refusal.values().length];
  private final Metrics.Counter in;
  private final Metrics.Counter out;
  private final Metrics.Counter[] webSocketConnections =
      new Metrics.Counter[WebSocketOutcome.values().length];
  private final ConcurrentHashMap<String, Metrics.Counter> webSocketFrames =
      new ConcurrentHashMap<>();
  private final Metrics.Counter[][] compressionBytes =
      new Metrics.Counter[Coding.values().length][Form.values().length];
  private final Metrics.Timer[][] compressionTime =
      new Metrics.Timer[2][Coding.values().length]; // direction: 0 in, 1 out
  private final Metrics.Counter[][] compressionResponses =
      new Metrics.Counter[Coding.values().length][Outcome.values().length];

  ListenerMetrics(Metrics metrics, String listener) {
    this.metrics = metrics;
    this.listener = listener;
    this.enabled = metrics != Metrics.NOOP;
    if (enabled) {
      accepted = counter(ACCEPTED, "listener", listener);
      for (var refusal : Refusal.values()) {
        refused[refusal.ordinal()] = counter(REJECTED, "listener", listener, "reason", refusal.tag);
      }
      in = counter(BYTES, "listener", listener, "direction", "in");
      out = counter(BYTES, "listener", listener, "direction", "out");
      for (var outcome : WebSocketOutcome.values()) {
        webSocketConnections[outcome.ordinal()] =
            counter(WEB_SOCKET_CONNECTIONS, "listener", listener, "outcome", outcome.tag);
      }
      for (var coding : Coding.values()) {
        for (var form : Form.values()) {
          compressionBytes[coding.ordinal()][form.ordinal()] =
              counter(
                  COMPRESSION_BYTES, "listener", listener, "coding", coding.tag, "form", form.tag);
        }
        for (var outcome : Outcome.values()) {
          compressionResponses[coding.ordinal()][outcome.ordinal()] =
              counter(
                  COMPRESSION_RESPONSES,
                  "listener",
                  listener,
                  "coding",
                  coding.tag,
                  "outcome",
                  outcome.tag);
        }
        for (int direction = 0; direction < 2; direction++) {
          compressionTime[direction][coding.ordinal()] =
              timer(
                  COMPRESSION_TIME,
                  "listener",
                  listener,
                  "coding",
                  coding.tag,
                  "direction",
                  direction == 0 ? "in" : "out");
        }
      }
    } else {
      accepted = null;
      in = null;
      out = null;
    }
  }

  boolean enabled() {
    return enabled;
  }

  /** Counts a connection that got a slot. */
  void accepted() {
    add(accepted, 1);
  }

  /** Counts a connection closed at once instead of served. */
  void refused(Refusal refusal) {
    add(refused[refusal.ordinal()], 1);
  }

  /** Counts bytes read from the socket (encrypted bytes on a TLS listener). */
  void bytesIn(long bytes) {
    add(in, bytes);
  }

  /** Counts bytes written to the socket (encrypted bytes on a TLS listener). */
  void bytesOut(long bytes) {
    add(out, bytes);
  }

  /**
   * Counts a response the listener gave without admission; the status comes from the transport's
   * own set.
   */
  void answered(int status) {
    if (!enabled) {
      return;
    }
    try {
      answers
          .computeIfAbsent(
              status,
              code ->
                  metrics.counter(ANSWERS, "listener", listener, "status", Integer.toString(code)))
          .increment();
    } catch (RuntimeException failure) {
      dropped(failure);
    }
  }

  /** Counts one WebSocket handshake outcome; the tag comes from this class's fixed set. */
  void webSocket(WebSocketOutcome outcome) {
    add(webSocketConnections[outcome.ordinal()], 1);
  }

  /**
   * Counts one WebSocket frame. Both tags come from fixed sets in the transport, never from a peer.
   *
   * @param direction "in" or "out"
   * @param kind "text", "binary" or "control"
   */
  void frame(String direction, String kind) {
    if (!enabled) {
      return;
    }
    try {
      webSocketFrames
          .computeIfAbsent(
              direction + ":" + kind,
              ignored ->
                  metrics.counter(
                      WEB_SOCKET_FRAMES,
                      "listener",
                      listener,
                      "direction",
                      direction,
                      "kind",
                      kind))
          .increment();
    } catch (RuntimeException failure) {
      dropped(failure);
    }
  }

  /**
   * Records one coding operation. {@code direction} is "in" for a decoded request or "out" for a
   * compressed response; the byte counts are the wire bytes (compressed) and the application's
   * representation bytes (uncompressed). {@code successful} says whether a smaller response was
   * actually written, which counts only in the "out" direction.
   */
  void compression(
      String direction,
      String coding,
      long wireBytes,
      long representationBytes,
      long nanos,
      boolean successful) {
    if (!enabled) {
      return;
    }
    int code = coding.equals("gzip") ? Coding.GZIP.ordinal() : Coding.DEFLATE.ordinal();
    add(compressionBytes[code][Form.WIRE.ordinal()], wireBytes);
    add(compressionBytes[code][Form.REPRESENTATION.ordinal()], representationBytes);
    record(compressionTime[direction.equals("in") ? 0 : 1][code], nanos);
    if (direction.equals("out")) {
      add(
          compressionResponses[code][(successful ? Outcome.COMPRESSED : Outcome.SKIPPED).ordinal()],
          1);
    }
  }

  private Metrics.Counter counter(String name, String... tags) {
    try {
      return metrics.counter(name, tags);
    } catch (RuntimeException failure) {
      dropped(failure);
      return null;
    }
  }

  private Metrics.Timer timer(String name, String... tags) {
    try {
      return metrics.timer(name, tags);
    } catch (RuntimeException failure) {
      dropped(failure);
      return null;
    }
  }

  private void record(Metrics.Timer value, long nanos) {
    if (value == null) {
      return;
    }
    try {
      value.record(nanos);
    } catch (RuntimeException failure) {
      dropped(failure);
    }
  }

  private void add(Metrics.Counter counter, long amount) {
    if (counter == null) {
      return;
    }
    try {
      counter.add(amount);
    } catch (RuntimeException failure) {
      dropped(failure);
    }
  }

  private void dropped(RuntimeException failure) {
    if (reported.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "The metrics implementation failed; this and later failing measurements are dropped",
          failure);
    }
  }
}
