package com.jsgalactic.axiom.application;

import com.jsgalactic.axiom.context.Middleware;
import com.jsgalactic.axiom.lifecycle.TlsOptions;
import java.util.Objects;
import java.util.Optional;

/**
 * Opt-in settings for a separate management listener, passed to {@link
 * Application#management(ManagementOptions)}. Nothing is bound until the application's first {@link
 * Application#listen(java.net.InetSocketAddress)}, and an application without these settings keeps
 * a single listener.
 *
 * <p>The listener serves only health probes and a metrics scrape. It never runs application routes,
 * middleware or user handlers. The defaults bind the loopback address, refuse a wildcard bind, use
 * plain HTTP and bound both request bodies and response text. HTTPS can reuse the application
 * listener's certificate or use one configured only for management. Instances are immutable.
 */
public final class ManagementOptions {
  /** Loopback host used when none is set. */
  public static final String DEFAULT_HOST = "127.0.0.1";

  /** Path of the metrics scrape. */
  public static final String METRICS_PATH = "/metrics";

  /** Largest request body the management listener accepts. */
  public static final int MAX_BODY_BYTES = 64 * 1024;

  /** Largest response body the management listener produces. */
  public static final int MAX_RESPONSE_BYTES = 64 * 1024;

  /**
   * Most {@link com.jsgalactic.axiom.observability.Health} instances a management listener uses.
   */
  public static final int MAX_HEALTH = 8;

  private final String host;
  private final int port;
  private final boolean tls;
  private final TlsOptions tlsOptions;
  private final Middleware metricsAccess;
  private final boolean allowWildcardBind;
  private final int maxRequestBody;
  private final int maxResponseBytes;

  private ManagementOptions(Builder b) {
    host = b.host;
    port = b.port;
    tls = b.tls;
    tlsOptions = b.tlsOptions;
    metricsAccess = b.metricsAccess;
    allowWildcardBind = b.allowWildcardBind;
    maxRequestBody = b.maxRequestBody;
    maxResponseBytes = b.maxResponseBytes;
  }

  /**
   * Options for a loopback listener on the given port with every other setting at its default.
   *
   * @param port port, or zero for an allocated port
   * @return the options
   * @throws IllegalArgumentException if the port is out of range
   */
  public static ManagementOptions of(int port) {
    return builder().port(port).build();
  }

  /**
   * Starts a builder with the default host, an ephemeral port and bounded diagnostics.
   *
   * @return a new builder
   */
  public static Builder builder() {
    return new Builder();
  }

  /**
   * Starts a builder holding these options' values.
   *
   * @return a new builder
   */
  public Builder toBuilder() {
    var b = new Builder();
    b.host = host;
    b.port = port;
    b.tls = tls;
    b.tlsOptions = tlsOptions;
    b.metricsAccess = metricsAccess;
    b.allowWildcardBind = allowWildcardBind;
    b.maxRequestBody = maxRequestBody;
    b.maxResponseBytes = maxResponseBytes;
    return b;
  }

  /**
   * @return host name or address to bind, {@value #DEFAULT_HOST} by default
   */
  public String host() {
    return host;
  }

  /**
   * @return port to bind, or zero for an allocated port
   */
  public int port() {
    return port;
  }

  /**
   * @return whether the listener reuses the first application listener's TLS material
   */
  public boolean tls() {
    return tls;
  }

  /**
   * Returns an explicit certificate for the management listener, when one was set. It replaces the
   * application listener's material even when {@link #tls()} is also set.
   *
   * @return the management listener's own TLS settings, or empty to reuse the application's
   */
  public Optional<TlsOptions> tlsOptions() {
    return Optional.ofNullable(tlsOptions);
  }

  /**
   * Returns the middleware guarding the metrics scrape, when one was set. Health probes are never
   * guarded, so orchestrator probes keep working.
   *
   * @return the access policy for {@code /metrics}, or empty for an open scrape
   */
  public Optional<Middleware> metricsAccess() {
    return Optional.ofNullable(metricsAccess);
  }

  /**
   * @return whether a wildcard bind address is accepted
   */
  public boolean allowWildcardBind() {
    return allowWildcardBind;
  }

  /**
   * @return largest accepted request body in bytes
   */
  public int maxRequestBody() {
    return maxRequestBody;
  }

  /**
   * @return largest produced response body in bytes
   */
  public int maxResponseBytes() {
    return maxResponseBytes;
  }

  /** Describes the options without claiming a bound address. */
  @Override
  public String toString() {
    return "ManagementOptions[host="
        + host
        + ", port="
        + port
        + ", tls="
        + tls
        + ", tlsOptions="
        + (tlsOptions == null ? "reuse" : "explicit")
        + ", metricsAccess="
        + (metricsAccess == null ? "none" : "set")
        + ", allowWildcardBind="
        + allowWildcardBind
        + ", maxRequestBody="
        + maxRequestBody
        + ", maxResponseBytes="
        + maxResponseBytes
        + "]";
  }

  /**
   * Collects settings before {@link #build()}. Each setter validates its value at once. Not
   * thread-safe; the built options are immutable.
   */
  public static final class Builder {
    private String host = DEFAULT_HOST;
    private int port;
    private boolean tls;
    private TlsOptions tlsOptions;
    private Middleware metricsAccess;
    private boolean allowWildcardBind;
    private int maxRequestBody = MAX_BODY_BYTES;
    private int maxResponseBytes = MAX_RESPONSE_BYTES;

    private Builder() {}

    /**
     * Sets the bind host. A wildcard address such as {@code 0.0.0.0} or {@code ::} is refused at
     * startup unless {@link #allowWildcardBind(boolean)} is also set. The default is {@value
     * ManagementOptions#DEFAULT_HOST}.
     *
     * @param host host name or numeric address
     * @return this builder
     */
    public Builder host(String host) {
      this.host = Objects.requireNonNull(host, "host");
      if (host.isBlank()) {
        throw new IllegalArgumentException("Management host must not be blank");
      }
      return this;
    }

    /**
     * Sets the bind port.
     *
     * @param port zero to allocate a port, or 1 to 65535
     * @return this builder
     * @throws IllegalArgumentException if the port is out of range
     */
    public Builder port(int port) {
      if (port < 0 || port > 65535) {
        throw new IllegalArgumentException("Management port must be from 0 to 65535: " + port);
      }
      this.port = port;
      return this;
    }

    /**
     * Serves HTTPS instead of HTTP, reusing the TLS material of the first application listener. The
     * application listener must itself have TLS configured unless {@link #tls(TlsOptions)} also
     * supplies a certificate. Off by default.
     *
     * @param enabled true to reuse the application listener's TLS material
     * @return this builder
     */
    public Builder tls(boolean enabled) {
      tls = enabled;
      return this;
    }

    /**
     * Serves HTTPS with a certificate distinct from the application listener's. Setting a
     * certificate also enables TLS, so calling {@link #tls(boolean)} is unnecessary; when both are
     * set, these options win. The material is validated when the management listener starts.
     *
     * @param options the management listener's TLS settings; null clears an earlier value
     * @return this builder
     */
    public Builder tls(TlsOptions options) {
      tlsOptions = options;
      return this;
    }

    /**
     * Guards the metrics scrape with application middleware. The health probes stay open, so
     * orchestrator probes never need credentials; only {@code /metrics} runs this policy. Use any
     * core middleware, for example {@code Security.of(authenticator).hasRole("ops")} from {@code
     * axiom-security}, a Bearer check, or mTLS through {@link #tls(TlsOptions)}.
     *
     * @param middleware access policy for {@code /metrics}; null leaves the scrape open
     * @return this builder
     */
    public Builder metricsAccess(Middleware middleware) {
      metricsAccess = middleware;
      return this;
    }

    /**
     * Explicitly permits a wildcard management bind. Off by default: a wildcard exposes diagnostics
     * on every interface of the host, including public ones.
     *
     * @param allowed true to permit {@code 0.0.0.0} and {@code ::}
     * @return this builder
     */
    public Builder allowWildcardBind(boolean allowed) {
      allowWildcardBind = allowed;
      return this;
    }

    /**
     * Caps the request body the management listener accepts. Diagnostics are GET requests; a larger
     * body is answered 413. The default is {@value #MAX_BODY_BYTES} bytes.
     *
     * @param bytes zero to {@value #MAX_BODY_BYTES}
     * @return this builder
     * @throws IllegalArgumentException if out of range
     */
    public Builder maxRequestBody(int bytes) {
      if (bytes < 0 || bytes > MAX_BODY_BYTES) {
        throw new IllegalArgumentException(
            "Management maxRequestBody must be from 0 to " + MAX_BODY_BYTES + ": " + bytes);
      }
      maxRequestBody = bytes;
      return this;
    }

    /**
     * Caps the text the metrics scrape returns, so a third-party metrics implementation cannot make
     * an opaque endpoint unbounded. The default is {@value #MAX_RESPONSE_BYTES} bytes.
     *
     * @param bytes 1 to {@value #MAX_RESPONSE_BYTES}
     * @return this builder
     * @throws IllegalArgumentException if out of range
     */
    public Builder maxResponseBytes(int bytes) {
      if (bytes < 1 || bytes > MAX_RESPONSE_BYTES) {
        throw new IllegalArgumentException(
            "Management maxResponseBytes must be from 1 to " + MAX_RESPONSE_BYTES + ": " + bytes);
      }
      maxResponseBytes = bytes;
      return this;
    }

    /**
     * Builds immutable options.
     *
     * @return the options
     */
    public ManagementOptions build() {
      return new ManagementOptions(this);
    }
  }
}
