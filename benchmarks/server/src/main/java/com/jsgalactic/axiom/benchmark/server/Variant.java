package com.jsgalactic.axiom.benchmark.server;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.application.Application;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The two in-repo Axiom configurations used as benchmark variants.
 *
 * <p>Both are ordinary Axiom applications: A answers a plain response, B routes a path capture and
 * encodes a record with the JSON codec installed on the runtime class path. No external framework
 * is part of the workload. The bodies and headers are pinned here so correctness gates compare
 * exact values rather than just statuses.
 */
enum Variant {
  /** A fixed plain-text response on a literal route. */
  PLAIN("plain", "/plain", "benchmark-plain", "text/plain; charset=utf-8"),

  /** A path capture encoded through the real JSON codec. */
  JSON("json", "/json/42", "{\"id\":\"42\",\"n\":42}", "application/json");

  static final String VARIANT_HEADER = "X-Benchmark-Variant";

  private final String name;
  private final String path;
  private final String body;
  private final String contentType;

  Variant(String name, String path, String body, String contentType) {
    this.name = name;
    this.path = path;
    this.body = body;
    this.contentType = contentType;
  }

  /**
   * Returns the short identifier used in trial names and evidence.
   *
   * @return the variant name
   */
  String id() {
    return name;
  }

  /**
   * Returns the request target used by gates and the load generator.
   *
   * @return absolute path of the workload route
   */
  String path() {
    return path;
  }

  /**
   * Returns the exact response body expected from this variant.
   *
   * @return expected body text
   */
  String body() {
    return body;
  }

  /**
   * Returns the expected raw body bytes in UTF-8.
   *
   * @return expected body bytes
   */
  byte[] bodyBytes() {
    return body.getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Returns the exact Content-Type expected from this variant.
   *
   * @return expected content type
   */
  String contentType() {
    return contentType;
  }

  /**
   * Builds the Axiom application for this variant, without starting a listener.
   *
   * @return a configuring application
   */
  Application createApplication() {
    var app = Axiom.create();
    if (this == PLAIN) {
      app.get("/plain", ctx -> ctx.text(body).withHeader(VARIANT_HEADER, name));
    } else {
      app.get(
          "/json/:id",
          ctx -> ctx.json(new Payload(ctx.path("id"), 42)).withHeader(VARIANT_HEADER, name));
    }
    return app;
  }

  /**
   * Resolves a single-letter or full variant name from the command line.
   *
   * @param text A, B, plain or json (case insensitive)
   * @return the matching variant
   */
  static Variant from(String text) {
    return switch (text.toLowerCase(Locale.ROOT)) {
      case "a", "plain" -> PLAIN;
      case "b", "json" -> JSON;
      default -> throw new IllegalArgumentException("Unknown workload variant: " + text);
    };
  }

  /** The record encoded by the routed JSON variant, in a stable property order. */
  record Payload(String id, int n) {}
}
