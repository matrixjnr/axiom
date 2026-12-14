package com.jsgalactic.axiom.server.internal;

import static java.lang.Runtime.getRuntime;

import com.jsgalactic.axiom.Axiom;
import com.jsgalactic.axiom.application.Application;
import com.jsgalactic.axiom.application.ManagementOptions;
import com.jsgalactic.axiom.context.ErrorHandler;
import com.jsgalactic.axiom.context.Handler;
import com.jsgalactic.axiom.context.Middleware;
import com.jsgalactic.axiom.context.StreamingHandler;
import com.jsgalactic.axiom.error.AxiomException;
import com.jsgalactic.axiom.error.NotAcceptableException;
import com.jsgalactic.axiom.error.PayloadTooLargeException;
import com.jsgalactic.axiom.error.UnsupportedMediaTypeException;
import com.jsgalactic.axiom.execution.AdmissionPolicy;
import com.jsgalactic.axiom.execution.ExecutionBudget;
import com.jsgalactic.axiom.execution.ExecutionContext;
import com.jsgalactic.axiom.execution.StreamPolicy;
import com.jsgalactic.axiom.http.BodyReader;
import com.jsgalactic.axiom.http.Request;
import com.jsgalactic.axiom.http.Response;
import com.jsgalactic.axiom.http.spi.HttpTransportProvider;
import com.jsgalactic.axiom.lifecycle.ListenerOptions;
import com.jsgalactic.axiom.lifecycle.Server;
import com.jsgalactic.axiom.observability.Health;
import com.jsgalactic.axiom.observability.Metrics;
import com.jsgalactic.axiom.observability.TraceContext;
import com.jsgalactic.axiom.routing.Route;
import com.jsgalactic.axiom.routing.RouteDoc;
import com.jsgalactic.axiom.routing.RouteGroup;
import com.jsgalactic.axiom.server.internal.WebSocketAccess.WebSocketRoute;
import com.jsgalactic.axiom.server.internal.execution.RequestDispatcher;
import com.jsgalactic.axiom.websocket.WebSocketHandler;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

final class DefaultApplication implements Application, ExecutionAccess, WebSocketAccess {
  /**
   * Immutable configuration published at startup. The request path reads it through one volatile
   * field and takes no lock; {@code router} is null once the application closes. The dispatcher is
   * the single budget every listener and test client of this application draws from.
   */
  private record Runtime(
      CompiledRouter router,
      Handler unmatched,
      List<Route> routes,
      Set<Route> routeSet,
      Map<Route, RouteDoc> docs,
      ExecutionBudget budget,
      RequestDispatcher execution,
      Map<Route, StreamPolicy> streamPolicies,
      StreamPolicy defaultStreamPolicy,
      Codecs codecs,
      int maxRequestBody,
      Set<Route> streamingRoutes,
      CompiledRouter webSocketRouter,
      Map<Route, WebSocketHandler> webSocketHandlers,
      Map<Route, Object> webSocketKeys) {
    /** Drops every reference to application handlers, middleware and error handlers. */
    Runtime withoutRouter() {
      return new Runtime(
          null,
          null,
          routes,
          routeSet,
          docs,
          budget,
          execution,
          streamPolicies,
          defaultStreamPolicy,
          codecs,
          maxRequestBody,
          streamingRoutes,
          null,
          Map.of(),
          Map.of());
    }
  }

  /** One registered route before startup: its handler, scope and route-level middleware. */
  private record Registration(Handler handler, Scope scope, List<Middleware> middleware) {}

  /** Largest configurable request body; bodies are buffered in memory before the handler runs. */
  static final int MAX_REQUEST_BODY_LIMIT = 64 * 1024 * 1024;

  /** Streams get their own lane so that idle subscribers cannot exhaust request capacity. */
  private static final StreamPolicy DEFAULT_STREAM_POLICY = StreamPolicy.reject(36);

  private static final System.Logger LOG = System.getLogger(DefaultApplication.class.getName());

  // Configuration state; guarded by this until startup publishes a runtime snapshot.
  private final Map<Route, Registration> registrations = new LinkedHashMap<>();
  private final Scope root = new Scope(null, "");
  private final Map<Route, StreamPolicy> streamPolicies = new LinkedHashMap<>();
  private final Map<Route, RouteDoc> routeDocs = new LinkedHashMap<>();
  private final Set<Route> streamingRoutes = new HashSet<>();
  private final Map<String, Route> shapes = new HashMap<>();
  private final Map<Route, WebSocketHandler> webSockets = new LinkedHashMap<>();
  private final Map<String, Route> webSocketShapes = new HashMap<>();
  private final Set<String> recognizedMethods = new TreeSet<>();
  private Handler notFoundHandler;
  private Handler methodNotAllowedHandler;
  private Handler notImplementedHandler;

  /** Group callbacks currently running; startup is refused while any is open. */
  private int openGroups;

  private final List<Server> listeners = new ArrayList<>();
  private volatile ManagementOptions management;
  private volatile Server managementServer;

  /** Guards management startup; binding may block and never holds the lifecycle lock. */
  private final Object managementLock = new Object();

  /** True once this application has bound (or is binding) its management listener. */
  private boolean managementStarted;

  /** Health probes for the management listener; guarded by this. */
  private final List<Health> managementHealth = new ArrayList<>();

  /** Immutable view of the probes above, read by management handlers without a lock. */
  private volatile List<Health> healthSnapshot = List.of();

  private volatile ExecutionBudget executionBudget = ExecutionBudget.defaults();
  private volatile StreamPolicy streamPolicy = DEFAULT_STREAM_POLICY;
  private volatile Metrics metrics = Metrics.NOOP;
  private volatile FailureLog failureLog = FailureLog.DEFAULT;
  private volatile boolean developmentErrors;
  private volatile Duration requestTimeout = Duration.ofSeconds(10);
  private final Map<Route, Duration> requestTimeouts = new HashMap<>();
  private volatile int maxRequestBody = 1024 * 1024;
  private volatile State state = State.CONFIGURING;
  private volatile Runtime runtime;
  private final ShutdownHooks hooks;

  /** The registered JVM shutdown hook, or null; guarded by this. */
  private Thread shutdownHook;

  /** The longest shutdown grace period of any listener bound so far; guarded by this. */
  private Duration longestGrace = ListenerOptions.defaults().shutdownGrace();

  /** Registration of JVM shutdown hooks; a seam so tests can run a hook without ending the JVM. */
  interface ShutdownHooks {
    void add(Thread hook);

    void remove(Thread hook);
  }

  /**
   * How the shutdown hook waits for balancers to notice the drain; a seam so tests need not wait.
   */
  interface DrainPause {
    void pause(Duration delay) throws InterruptedException;
  }

  private final List<Runnable> drainActions = new ArrayList<>();
  private final List<Runnable> closeActions = new ArrayList<>();
  private Duration drainDelay = Duration.ZERO;
  private DrainPause drainPause = delay -> Thread.sleep(delay);

  /** Replaces the wait of the shutdown hook; for tests. */
  void drainPause(DrainPause pause) {
    this.drainPause = Objects.requireNonNull(pause, "pause");
  }

  /** Time added to the longest grace period for the stop of executors and event loops. */
  static final Duration SHUTDOWN_HOOK_MARGIN = Duration.ofSeconds(5);

  private final Duration hookMargin;

  DefaultApplication() {
    this(
        new ShutdownHooks() {
          @Override
          public void add(Thread hook) {
            getRuntime().addShutdownHook(hook);
          }

          @Override
          public void remove(Thread hook) {
            getRuntime().removeShutdownHook(hook);
          }
        });
  }

  DefaultApplication(ShutdownHooks hooks) {
    this(hooks, SHUTDOWN_HOOK_MARGIN);
  }

  DefaultApplication(ShutdownHooks hooks, Duration hookMargin) {
    this.hooks = hooks;
    this.hookMargin = hookMargin;
  }

  @Override
  public Server listen(InetSocketAddress address, ListenerOptions options) throws IOException {
    Objects.requireNonNull(address, "address");
    Objects.requireNonNull(options, "options");
    if (state == State.CLOSED) {
      throw new IllegalStateException("Application is closed");
    }
    if (developmentErrors
        && (address.isUnresolved() || !address.getAddress().isLoopbackAddress())) {
      throw new IllegalStateException(
          "Development errors expose exception details in responses and are"
              + " allowed only on a loopback address, not "
              + address);
    }
    // Resolve and validate the management address before binding anything, so a bad bind leaves
    // neither a socket nor a listener behind.
    var configured = management;
    var managementAddress = configured == null ? null : managementAddress(configured);
    // Provider discovery and binding can block; neither runs under the lifecycle lock.
    var providers = ServiceLoader.load(HttpTransportProvider.class).iterator();
    if (!providers.hasNext()) {
      throw new IllegalStateException("No HTTP transport provider; add axiom-http");
    }
    var provider = providers.next();
    if (providers.hasNext()) {
      throw new IllegalStateException("Multiple HTTP transport providers");
    }
    start();
    var server = provider.bind(this, address, options);
    Server managementServerBound = null;
    Application managementApp = null;
    ListenerOptions managementOptions = null;
    try {
      if (managementAddress != null) {
        synchronized (managementLock) {
          if (!managementStarted) {
            managementOptions = managementListenerOptions(configured, options);
            managementApp = createManagementApplication(configured);
            managementServerBound =
                provider.bind(managementApp, managementAddress, managementOptions);
            managementStarted = true;
          }
        }
      }
    } catch (IOException | RuntimeException failure) {
      server.close();
      if (managementServerBound != null) {
        managementServerBound.close();
      }
      if (managementApp != null) {
        managementApp.close();
      }
      throw failure;
    }
    try {
      adopt(server, options);
      if (managementServerBound != null) {
        adopt(managementServerBound, managementOptions);
        synchronized (managementLock) {
          managementServer = managementServerBound;
        }
      }
    } catch (RuntimeException failure) {
      // A concurrent close may have refused ownership; neither listener may be left unowned.
      if (managementServerBound != null) {
        managementServerBound.close();
      }
      if (managementApp != null) {
        managementApp.close();
      }
      throw failure;
    }
    return server;
  }

  /** Resolves the configured management address, refusing a wildcard unless allowed. */
  private static InetSocketAddress managementAddress(ManagementOptions options) {
    InetSocketAddress address;
    try {
      address = new InetSocketAddress(options.host(), options.port());
    } catch (IllegalArgumentException badHost) {
      throw new IllegalArgumentException("Invalid management host: " + options.host(), badHost);
    }
    if (address.isUnresolved()) {
      throw new IllegalArgumentException("Cannot resolve management host: " + options.host());
    }
    var inet = address.getAddress();
    if (inet.isAnyLocalAddress() && !options.allowWildcardBind()) {
      throw new IllegalArgumentException(
          "A wildcard management bind exposes diagnostics on every interface; "
              + "use a loopback or private address, or set allowWildcardBind(true) explicitly");
    }
    if (!inet.isLoopbackAddress()
        && !inet.isSiteLocalAddress()
        && !inet.isLinkLocalAddress()
        && !options.allowWildcardBind()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "The management listener binds a non-private address {0}; "
              + "restrict it to a trusted network",
          address);
    }
    return address;
  }

  /** Bounded transport limits of the management listener; application routes never reach it. */
  private static ListenerOptions managementListenerOptions(
      ManagementOptions management, ListenerOptions applicationOptions) {
    var builder =
        ListenerOptions.builder()
            .name("management")
            .ioThreads(2)
            .maxConnections(32)
            .maxLingeringConnections(0)
            .maxPipelinedRequests(2)
            .maxInFlightBodyBytes(Math.max(1, management.maxRequestBody()))
            .maxRequestLine(1024)
            .maxHeaderBytes(4096)
            .maxDiscardedInput(64 * 1024)
            .shutdownGrace(Duration.ofSeconds(2));
    var explicit = management.tlsOptions();
    if (explicit.isPresent()) {
      builder.tls(explicit.get());
    } else if (management.tls()) {
      var tls =
          applicationOptions
              .tls()
              .orElseThrow(() ->
                  new IllegalStateException(
                      "Management TLS reuses the first application listener's TLS material,"
                          + " but that listener serves plain HTTP"));
      builder.tls(tls);
    }
    return builder.build();
  }

  /**
   * Builds a separate application holding only framework-owned diagnostic routes. It shares the
   * application's deadline, admission and metrics, and is closed with it.
   */
  private Application createManagementApplication(ManagementOptions options) {
    var app = Axiom.create();
    app.maxRequestBody(options.maxRequestBody())
        .requestTimeout(requestTimeout)
        .admissionPolicy(admissionPolicy())
        .streamPolicy(streamPolicy())
        .metrics(metrics);
    if (!healthSnapshot.isEmpty()) {
      app.get(Health.STARTUP_PATH, context -> managementProbe(Health.STARTUP_PATH));
      app.get(Health.LIVE_PATH, context -> managementProbe(Health.LIVE_PATH));
      app.get("/health/liveness", context -> managementProbe(Health.LIVE_PATH));
      app.get(Health.READY_PATH, context -> managementProbe(Health.READY_PATH));
      app.get("/health/readiness", context -> managementProbe(Health.READY_PATH));
    }
    // Only the scrape is guarded: probes must stay callable by orchestrators without credentials.
    var metricsAccess = options.metricsAccess();
    if (metricsAccess.isPresent()) {
      app.get(
          ManagementOptions.METRICS_PATH,
          context -> managementMetrics(options),
          metricsAccess.get());
    } else {
      app.get(ManagementOptions.METRICS_PATH, context -> managementMetrics(options));
    }
    try {
      onClose(app::close);
    } catch (IllegalStateException closed) {
      app.close();
      throw closed;
    }
    app.start();
    return app;
  }

  /** Aggregates the registered probes into one small, opaque answer. */
  private Response managementProbe(String path) {
    boolean up = true;
    for (var health : healthSnapshot) {
      var report =
          switch (path) {
            case Health.STARTUP_PATH -> health.startup();
            case Health.LIVE_PATH -> health.liveness();
            default -> health.readiness();
          };
      up &= report.status() == Health.Status.UP;
    }
    var status = up ? "UP" : "DOWN";
    return Response.of(up ? 200 : 503, "{\"status\":\"" + status + "\"}")
        .withHeader("Content-Type", "application/json")
        .withHeader("Cache-Control", "no-store");
  }

  /** Serves the application's metrics SPI as bounded Prometheus text. */
  private Response managementMetrics(ManagementOptions options) {
    var text = metrics.prometheusText().orElse("");
    if (text.length() > options.maxResponseBytes()) {
      text = text.substring(0, options.maxResponseBytes());
    }
    return Response.of(200, text)
        .withHeader("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
        .withHeader("Cache-Control", "no-store");
  }

  @Override
  public synchronized Application management(ManagementOptions options) {
    requireState(State.CONFIGURING);
    management = Objects.requireNonNull(options, "options");
    return this;
  }

  @Override
  public Optional<ManagementOptions> management() {
    return Optional.ofNullable(management);
  }

  @Override
  public Optional<Server> managementServer() {
    synchronized (managementLock) {
      return Optional.ofNullable(managementServer);
    }
  }

  @Override
  public synchronized Application managementHealth(Health health) {
    Objects.requireNonNull(health, "health");
    if (state == State.CLOSED) {
      throw new IllegalStateException("Application is closed");
    }
    if (managementHealth.size() >= ManagementOptions.MAX_HEALTH) {
      if (management != null) {
        throw new IllegalStateException(
            "At most " + ManagementOptions.MAX_HEALTH + " Health instances can be exposed");
      }
      return this;
    }
    managementHealth.add(health);
    healthSnapshot = List.copyOf(managementHealth);
    return this;
  }

  /** Takes ownership of a bound listener, or closes it when the application closed meanwhile. */
  Server adopt(Server server, ListenerOptions options) {
    synchronized (this) {
      if (state != State.CLOSED) {
        listeners.removeIf(listener -> listener.termination().toCompletableFuture().isDone());
        listeners.add(server);
        if (options.shutdownGrace().compareTo(longestGrace) > 0) {
          longestGrace = options.shutdownGrace();
        }
        return server;
      }
    }
    // The application closed while binding; it must not leave an unowned listener behind.
    server.close();
    throw new IllegalStateException("Application closed while the listener was binding");
  }

  @Override
  public Application onClose(Runnable action) {
    Objects.requireNonNull(action, "action");
    synchronized (this) {
      if (state == State.CLOSED) {
        throw new IllegalStateException("Application is closed");
      }
      closeActions.add(action);
    }
    return this;
  }

  @Override
  public Application closeOnJvmShutdown() {
    return closeOnJvmShutdown(Duration.ZERO);
  }

  @Override
  public Application onDrain(Runnable action) {
    Objects.requireNonNull(action, "action");
    synchronized (this) {
      if (state == State.CLOSED) {
        throw new IllegalStateException("Application is closed");
      }
      drainActions.add(action);
    }
    return this;
  }

  @Override
  public Application closeOnJvmShutdown(Duration drainDelay) {
    Objects.requireNonNull(drainDelay, "drainDelay");
    if (drainDelay.isNegative() || drainDelay.compareTo(Duration.ofHours(1)) > 0) {
      throw new IllegalArgumentException("drainDelay must be from zero to one hour");
    }
    synchronized (this) {
      if (state == State.CLOSED) {
        throw new IllegalStateException("Application is closed");
      }
      if (shutdownHook != null) {
        return this;
      }
      this.drainDelay = drainDelay;
      var hook = new Thread(this::shutdownFromJvm, "axiom-shutdown");
      hooks.add(hook); // IllegalStateException when the JVM is already shutting down
      shutdownHook = hook;
    }
    return this;
  }

  /** The shutdown hook: closes the application, then waits for its listeners, within a bound. */
  private void shutdownFromJvm() {
    List<Runnable> drains;
    Duration pause;
    synchronized (this) {
      drains = List.copyOf(drainActions);
      pause = drainDelay;
    }
    for (var drain : drains) {
      try {
        drain.run();
      } catch (RuntimeException failure) {
        LOG.log(System.Logger.Level.WARNING, "A drain action failed", failure);
      }
    }
    if (!pause.isZero()) {
      try {
        drainPause.pause(pause);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
    List<Server> owned;
    Duration wait;
    synchronized (this) {
      owned = List.copyOf(listeners);
      wait = longestGrace.plus(hookMargin);
    }
    close();
    long deadline = System.nanoTime() + wait.toNanos();
    for (var server : owned) {
      try {
        server
            .termination()
            .toCompletableFuture()
            .get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (TimeoutException | ExecutionException unfinished) {
        LOG.log(
            System.Logger.Level.WARNING,
            "A listener had not terminated " + wait + " after JVM shutdown began",
            unfinished);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  @Override
  public Route route(String method, String path, Handler handler, Middleware... middleware) {
    return register(root, method, path, handler, middleware);
  }

  @Override
  public synchronized Application webSocket(String path, WebSocketHandler handler) {
    requireState(State.CONFIGURING);
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(handler, "handler");
    var route = new Route("GET", path);
    var previous = webSocketShapes.putIfAbsent(shape(path), route);
    if (previous != null) {
      throw new IllegalArgumentException(
          "Duplicate WebSocket route: " + previous.path() + " and " + path);
    }
    webSockets.put(route, handler);
    return this;
  }

  @Override
  public Application use(Middleware middleware) {
    root.use(middleware);
    return this;
  }

  @Override
  public Application group(String prefix, Consumer<RouteGroup> configure) {
    root.group(prefix, configure);
    return this;
  }

  private synchronized Route register(
      Scope scope, String method, String relativePath, Handler handler, Middleware[] middleware) {
    requireState(State.CONFIGURING);
    scope.requireOpen();
    Objects.requireNonNull(handler, "handler");
    Objects.requireNonNull(relativePath, "path");
    var routeMiddleware = List.of(Objects.requireNonNull(middleware, "middleware"));
    if (scope != root && !relativePath.isEmpty() && !relativePath.startsWith("/")) {
      throw new IllegalArgumentException(
          "A path in a route group must be empty or start with '/': " + relativePath);
    }
    var path = scope.prefix + relativePath;
    var route = new Route(method, path);
    if (method.equals("TRACE")) {
      // A TRACE response reflects the request, including credentials (cross-site tracing).
      throw new IllegalArgumentException(
          "TRACE routes are not supported: echoing requests can expose credentials");
    }
    if (method.equals("CONNECT")) {
      // CONNECT turns the connection into a tunnel; no transport supports that.
      throw new IllegalArgumentException(
          "CONNECT routes are not supported: CONNECT is answered 501");
    }
    if (registrations.containsKey(route)) {
      throw new IllegalArgumentException("Duplicate route: " + method + " " + path);
    }
    var previous = shapes.putIfAbsent(method + " " + shape(path), route);
    if (previous != null) {
      throw new IllegalArgumentException(
          "Ambiguous routes for " + method + ": " + previous.path() + " and " + path);
    }
    registrations.put(route, new Registration(handler, scope, routeMiddleware));
    if (handler instanceof StreamingHandler) {
      streamingRoutes.add(route);
    }
    return route;
  }

  @Override
  public synchronized Application notFound(Handler handler) {
    requireState(State.CONFIGURING);
    notFoundHandler = Objects.requireNonNull(handler, "handler");
    return this;
  }

  @Override
  public synchronized Application methodNotAllowed(Handler handler) {
    requireState(State.CONFIGURING);
    methodNotAllowedHandler = Objects.requireNonNull(handler, "handler");
    return this;
  }

  @Override
  public synchronized Application notImplemented(Handler handler) {
    requireState(State.CONFIGURING);
    notImplementedHandler = Objects.requireNonNull(handler, "handler");
    return this;
  }

  @Override
  public synchronized Application recognizeMethods(String... methods) {
    requireState(State.CONFIGURING);
    var declared = new TreeSet<String>();
    for (var method : Objects.requireNonNull(methods, "methods")) {
      Objects.requireNonNull(method, "method");
      new Request(method, "/"); // IllegalArgumentException ("Invalid HTTP method") for a non-token
      if (method.equals("CONNECT")) {
        throw new IllegalArgumentException(
            "CONNECT is answered 501 and cannot be declared as recognized");
      }
      declared.add(method);
    }
    recognizedMethods.addAll(declared);
    return this;
  }

  @Override
  public <E extends Exception> Application error(Class<E> type, ErrorHandler<? super E> handler) {
    root.error(type, handler);
    return this;
  }

  /**
   * Validates a group prefix appended to its parent's prefix: empty, or starting with '/', not
   * ending with '/', without a wildcard, and valid as a template on its own.
   */
  private static String groupPrefix(String parent, String prefix) {
    Objects.requireNonNull(prefix, "prefix");
    if (prefix.isEmpty()) {
      return parent;
    }
    if (!prefix.startsWith("/") || prefix.endsWith("/") || prefix.contains("/*")) {
      throw new IllegalArgumentException(
          "A group prefix must be empty or start with '/', must not end with '/'"
              + " and must not contain a wildcard: "
              + prefix);
    }
    var composed = parent + prefix;
    new Route("GET", composed);
    return composed;
  }

  /**
   * The application (root) or a route group. Mutable state is guarded by the application's
   * lifecycle lock; a group closes when its configuration callback returns.
   */
  private final class Scope implements RouteGroup {
    private final Scope parent;
    private final String prefix;
    private final List<Middleware> middleware = new ArrayList<>();
    private final Map<Class<?>, ErrorHandler<?>> errors = new LinkedHashMap<>();
    private boolean open = true;

    private Scope(Scope parent, String prefix) {
      this.parent = parent;
      this.prefix = prefix;
    }

    @Override
    public Route route(String method, String path, Handler handler, Middleware... routeMiddleware) {
      return register(this, method, path, handler, routeMiddleware);
    }

    @Override
    public RouteGroup use(Middleware added) {
      Objects.requireNonNull(added, "middleware");
      synchronized (DefaultApplication.this) {
        requireState(State.CONFIGURING);
        requireOpen();
        middleware.add(added);
      }
      return this;
    }

    @Override
    public <E extends Exception> RouteGroup error(Class<E> type, ErrorHandler<? super E> handler) {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(handler, "handler");
      synchronized (DefaultApplication.this) {
        requireState(State.CONFIGURING);
        requireOpen();
        if (errors.putIfAbsent(type, handler) != null) {
          throw new IllegalArgumentException(
              "An error handler is already registered for " + type.getName());
        }
      }
      return this;
    }

    /** Error handlers of this scope and its enclosing ones, innermost first. */
    private List<ErrorHandlers> errorScopes() {
      var scopes = new ArrayList<ErrorHandlers>();
      for (var scope = this; scope != null; scope = scope.parent) {
        scopes.add(new ErrorHandlers(scope.errors));
      }
      return scopes;
    }

    @Override
    public RouteGroup group(String childPrefix, Consumer<RouteGroup> configure) {
      Objects.requireNonNull(configure, "configure");
      Scope child;
      synchronized (DefaultApplication.this) {
        requireState(State.CONFIGURING);
        requireOpen();
        child = new Scope(this, groupPrefix(prefix, childPrefix));
        openGroups++;
      }
      // User code runs outside the lifecycle lock; each registration takes it again.
      try {
        configure.accept(child);
      } catch (Throwable failure) {
        // A partly configured group may lack middleware (authentication, for example) that
        // a later statement would have added, so nothing it registered may be served.
        synchronized (DefaultApplication.this) {
          rollBack(child);
        }
        throw failure;
      } finally {
        synchronized (DefaultApplication.this) {
          child.open = false;
          openGroups--;
        }
      }
      return this;
    }

    private boolean within(Scope ancestor) {
      for (var scope = this; scope != null; scope = scope.parent) {
        if (scope == ancestor) {
          return true;
        }
      }
      return false;
    }

    private void requireOpen() {
      if (!open) {
        throw new IllegalStateException(
            "Route group configuration has ended; register inside its callback");
      }
    }

    /**
     * Middleware of the enclosing groups and this one, outermost first, without the global ones.
     */
    private void collectGroupMiddleware(List<Middleware> into) {
      if (parent == null) {
        return;
      }
      parent.collectGroupMiddleware(into);
      into.addAll(middleware);
    }
  }

  /** Removes every route registered in a scope or its nested groups, with its shape and policy. */
  private void rollBack(Scope scope) {
    var removed = registrations.entrySet().iterator();
    while (removed.hasNext()) {
      var entry = removed.next();
      if (!entry.getValue().scope().within(scope)) {
        continue;
      }
      var route = entry.getKey();
      shapes.remove(route.method() + " " + shape(route.path()), route);
      executionBudget = executionBudget.withoutRoute(route);
      streamPolicies.remove(route);
      streamingRoutes.remove(route);
      routeDocs.remove(route);
      removed.remove();
    }
    scope.middleware.clear();
    scope.errors.clear();
  }

  /** Template shape with capture names erased; templates of equal shape match the same paths. */
  private static String shape(String path) {
    var shape = new StringBuilder(path.length());
    for (var segment : path.substring(1).split("/", -1)) {
      shape
          .append('/')
          .append(segment.startsWith(":") ? ":" : segment.startsWith("*") ? "*" : segment);
    }
    return shape.toString();
  }

  @Override
  public List<Route> routes() {
    var published = runtime;
    if (published != null) {
      return published.routes();
    }
    synchronized (this) {
      return runtime != null ? runtime.routes() : List.copyOf(registrations.keySet());
    }
  }

  @Override
  public synchronized Application start() {
    if (state == State.RUNNING) {
      return this;
    }
    requireState(State.CONFIGURING);
    if (openGroups > 0) {
      // A route of an open group could be compiled without the middleware its callback adds later.
      throw new IllegalStateException("Cannot start while a route group is being configured");
    }
    if (developmentErrors) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Development errors are on: responses describe exceptions."
              + " Never use them in production.");
    }
    var codecs = Codecs.discover(metrics);
    var global = List.copyOf(root.middleware);
    var rootScopes = root.errorScopes();
    var chains = new LinkedHashMap<Route, Handler>();
    registrations.forEach((route, registration) -> {
      var chain = new ArrayList<>(global);
      registration.scope().collectGroupMiddleware(chain);
      chain.addAll(registration.middleware());
      chains.put(
          route,
          Pipeline.compose(
              chain,
              registration.handler(),
              registration.scope().errorScopes(),
              failureLog,
              developmentErrors));
    });
    var router = CompiledRouter.compile(chains, Set.copyOf(recognizedMethods));
    // WebSocket routes live in a separate table: an upgrade request never runs HTTP middleware or
    // handlers, and an ordinary request to the same path keeps its normal route.
    var webSocketChains = new LinkedHashMap<Route, Handler>();
    webSockets.keySet().forEach(route -> webSocketChains.put(route, context -> null));
    var webSocketRouter = CompiledRouter.compile(webSocketChains);
    // Answers the router produces itself are wrapped by global middleware only.
    var unmatched =
        Pipeline.compose(
            global,
            unmatchedTerminal(notFoundHandler, methodNotAllowedHandler, notImplementedHandler),
            rootScopes,
            failureLog,
            developmentErrors);
    runtime = snapshot(router, unmatched, codecs, webSocketRouter);
    registrations.clear();
    shapes.clear();
    state = State.RUNNING;
    return this;
  }

  /**
   * The innermost step for requests no route serves: the router's own answer, or the handler the
   * application installed for its status. A handler runs with that status preset on the context;
   * the 405 {@code Allow} list is the router's whatever the handler sets. The automatic OPTIONS
   * answer (204) has no hook.
   */
  private static Handler unmatchedTerminal(
      Handler notFound, Handler methodNotAllowed, Handler notImplemented) {
    return context -> {
      var unmatched = (DefaultContext) context;
      var answer = unmatched.frameworkAnswer();
      var hook =
          switch (answer.status()) {
            case 404 -> notFound;
            case 405 -> methodNotAllowed;
            case 501 -> notImplemented;
            default -> null;
          };
      if (hook == null) {
        return answer;
      }
      unmatched.status(answer.status());
      var result = hook.handle(unmatched);
      var response = result instanceof Response given ? given : unmatched.response(result);
      return answer.status() == 405
          ? response.withHeader("Allow", answer.headers().get("Allow"))
          : response;
    };
  }

  private Runtime snapshot(
      CompiledRouter router, Handler unmatched, Codecs codecs, CompiledRouter webSocketRouter) {
    var routes = List.copyOf(registrations.keySet());
    var webSocketKeys = new HashMap<Route, Object>();
    webSockets.keySet().forEach(route -> webSocketKeys.put(route, new Object()));
    var budget = executionBudget;
    // One dispatcher owns the counters, queue and workers for the whole application.
    var execution = router == null ? null : new RequestDispatcher(budget, streamPolicy, metrics);
    return new Runtime(
        router,
        unmatched,
        routes,
        Set.copyOf(routes),
        Map.copyOf(routeDocs),
        budget,
        execution,
        Map.copyOf(streamPolicies),
        streamPolicy,
        codecs,
        maxRequestBody,
        Set.copyOf(streamingRoutes),
        webSocketRouter,
        Map.copyOf(webSockets),
        Map.copyOf(webSocketKeys));
  }

  @Override
  public Response handle(Request request) throws Exception {
    return handle(request, ExecutionContext.create(requestTimeout));
  }

  @Override
  public synchronized Application requestTimeout(Duration timeout) {
    requireState(State.CONFIGURING);
    ExecutionContext.create(timeout); // Rejects a budget that is not positive or exceeds one day.
    requestTimeout = timeout;
    return this;
  }

  @Override
  public Duration requestTimeout() {
    return requestTimeout;
  }

  private void requireRegistered(Route route) {
    Objects.requireNonNull(route, "route");
    var published = runtime;
    if (published != null
        ? !published.routeSet().contains(route)
        : !registrations.containsKey(route)) {
      throw notRegistered(route);
    }
  }

  @Override
  public synchronized Application requestTimeout(Route route, Duration timeout) {
    requireState(State.CONFIGURING);
    requireRegistered(route);
    ExecutionContext.create(timeout); // Rejects a budget that is not positive or exceeds one day.
    requestTimeouts.put(route, timeout);
    return this;
  }

  @Override
  public synchronized Duration requestTimeout(Route route) {
    requireRegistered(route);
    return requestTimeouts.getOrDefault(route, requestTimeout);
  }

  @Override
  public synchronized Application maxRequestBody(int bytes) {
    requireState(State.CONFIGURING);
    if (bytes < 0 || bytes > MAX_REQUEST_BODY_LIMIT) {
      throw new IllegalArgumentException(
          "Request body limit must be between 0 and " + MAX_REQUEST_BODY_LIMIT + " bytes");
    }
    maxRequestBody = bytes;
    return this;
  }

  @Override
  public int maxRequestBody() {
    return maxRequestBody;
  }

  @Override
  public synchronized Application admissionPolicy(AdmissionPolicy policy) {
    Objects.requireNonNull(policy, "policy");
    return executionBudget(new ExecutionBudget(policy, executionBudget.routePolicies()));
  }

  @Override
  public AdmissionPolicy admissionPolicy() {
    return executionBudget().aggregate();
  }

  @Override
  public Application admissionPolicy(Route route, AdmissionPolicy policy) {
    return executionBudget(route, policy);
  }

  @Override
  public AdmissionPolicy admissionPolicy(Route route) {
    return executionBudget(route);
  }

  @Override
  public synchronized Application executionBudget(ExecutionBudget budget) {
    requireState(State.CONFIGURING);
    Objects.requireNonNull(budget, "budget");
    for (var route : budget.routePolicies().keySet()) {
      if (!registrations.containsKey(route)) {
        throw notRegistered(route);
      }
    }
    executionBudget = budget;
    return this;
  }

  @Override
  public ExecutionBudget executionBudget() {
    return executionBudget;
  }

  @Override
  public synchronized Application executionBudget(Route route, AdmissionPolicy policy) {
    requireState(State.CONFIGURING);
    Objects.requireNonNull(route, "route");
    if (!registrations.containsKey(route)) {
      throw notRegistered(route);
    }
    executionBudget = executionBudget.withRoute(route, Objects.requireNonNull(policy, "policy"));
    return this;
  }

  @Override
  public AdmissionPolicy executionBudget(Route route) {
    Objects.requireNonNull(route, "route");
    var published = runtime;
    if (published == null) {
      synchronized (this) {
        published = runtime;
        if (published == null) {
          if (!registrations.containsKey(route)) {
            throw notRegistered(route);
          }
          return executionBudget.policy(route);
        }
      }
    }
    if (!published.routeSet().contains(route)) {
      throw notRegistered(route);
    }
    return published.budget().policy(route);
  }

  /**
   * Returns the application-owned execution budget for a transport or the test client. Reading
   * starts a still-configuring application so that a directly bound listener shares the same
   * dispatcher as one bound through {@link #listen}.
   */
  @Override
  public synchronized RequestDispatcher execution() {
    if (runtime == null) {
      start();
    }
    var published = acceptingRuntime();
    return published.execution();
  }

  @Override
  public synchronized Application streamPolicy(StreamPolicy policy) {
    requireState(State.CONFIGURING);
    streamPolicy = Objects.requireNonNull(policy, "policy");
    return this;
  }

  @Override
  public StreamPolicy streamPolicy() {
    return streamPolicy;
  }

  @Override
  public synchronized Application streamPolicy(Route route, StreamPolicy policy) {
    requireState(State.CONFIGURING);
    Objects.requireNonNull(route, "route");
    if (!registrations.containsKey(route)) {
      throw notRegistered(route);
    }
    streamPolicies.put(route, Objects.requireNonNull(policy, "policy"));
    return this;
  }

  @Override
  public StreamPolicy streamPolicy(Route route) {
    Objects.requireNonNull(route, "route");
    var published = runtime;
    if (published == null) {
      synchronized (this) {
        published = runtime;
        if (published == null) {
          if (!registrations.containsKey(route)) {
            throw notRegistered(route);
          }
          return streamPolicies.getOrDefault(route, streamPolicy);
        }
      }
    }
    if (!published.routeSet().contains(route)) {
      throw notRegistered(route);
    }
    return published.streamPolicies().getOrDefault(route, published.defaultStreamPolicy());
  }

  @Override
  public boolean streamsBody(Route route) {
    Objects.requireNonNull(route, "route");
    var published = runtime;
    if (published != null) {
      return published.streamingRoutes().contains(route);
    }
    synchronized (this) {
      return runtime != null
          ? runtime.streamingRoutes().contains(route)
          : streamingRoutes.contains(route);
    }
  }

  @Override
  public synchronized Application describe(Route route, RouteDoc doc) {
    requireState(State.CONFIGURING);
    Objects.requireNonNull(route, "route");
    Objects.requireNonNull(doc, "doc");
    if (!registrations.containsKey(route)) {
      throw notRegistered(route);
    }
    routeDocs.put(route, doc);
    return this;
  }

  @Override
  public synchronized Optional<RouteDoc> doc(Route route) {
    Objects.requireNonNull(route, "route");
    var published = runtime;
    if (published != null
        ? !published.routeSet().contains(route)
        : !registrations.containsKey(route)) {
      throw notRegistered(route);
    }
    return Optional.ofNullable(routeDocs.get(route));
  }

  @Override
  public synchronized Application metrics(Metrics metrics) {
    requireState(State.CONFIGURING);
    this.metrics = Objects.requireNonNull(metrics, "metrics");
    return this;
  }

  @Override
  public Metrics metrics() {
    return metrics;
  }

  @Override
  public synchronized Application developmentErrors() {
    requireState(State.CONFIGURING);
    developmentErrors = true;
    return this;
  }

  @Override
  public synchronized Application failureLog(System.Logger logger, System.Logger.Level level) {
    requireState(State.CONFIGURING);
    failureLog = new FailureLog(logger, level);
    return this;
  }

  @Override
  public Optional<Route> resolve(Request request) {
    Objects.requireNonNull(request, "request");
    var match = acceptingRouter().match(request);
    return match == null || !match.methodAllowed() ? Optional.empty() : Optional.of(match.route());
  }

  @Override
  public Optional<WebSocketRoute> route(Request request) {
    Objects.requireNonNull(request, "request");
    var published = acceptingRuntime();
    if (published.webSocketRouter() == null) {
      return Optional.empty();
    }
    var match = published.webSocketRouter().match(request);
    if (match == null || !match.methodAllowed()) {
      return Optional.empty();
    }
    var handler = published.webSocketHandlers().get(match.route());
    return handler == null
        ? Optional.empty()
        : Optional.of(
            new WebSocketRoute(
                match.route(), handler, published.webSocketKeys().get(match.route())));
  }

  private static IllegalArgumentException notRegistered(Route route) {
    return new IllegalArgumentException("Route is not registered: " + route);
  }

  /** Admission check for the request path: reads the published snapshot without locking. */
  private CompiledRouter acceptingRouter() {
    return acceptingRuntime().router();
  }

  private Runtime acceptingRuntime() {
    var published = runtime;
    if (published == null || published.router() == null) {
      throw new IllegalStateException("Expected application state RUNNING but was " + state);
    }
    return published;
  }

  @Override
  public Response handle(Request request, ExecutionContext execution) throws Exception {
    return handle(request, execution, null);
  }

  @Override
  public Response handle(Request request, ExecutionContext execution, BodyReader reader)
      throws Exception {
    Objects.requireNonNull(execution, "execution");
    Objects.requireNonNull(request, "request");
    // Admission ends here. User code never runs under the lifecycle lock.
    var published = acceptingRuntime();
    if (execution.isExpired()) {
      throw new TimeoutException("Request deadline exceeded");
    }
    Response response;
    try {
      response = dispatch(published, request, execution, reader);
    } catch (AxiomException failure) {
      // Failures before routing (413) and exceptions of afterError, which the chain did not map.
      if (failure.status() >= 500) {
        failureLog.failure(
            "Request "
                + TraceContext.correlation(execution.requestId(), request)
                + " failed with "
                + failure.status()
                + " "
                + failure.code(),
            failure);
      }
      response = Problems.response(failure, execution.requestId());
    }
    return request.method().equals("HEAD") ? head(response) : response;
  }

  /**
   * Strips the body of a HEAD response. A successful response with content (2xx other than 204 and
   * 205) instead carries {@code Content-Length} set to the encoded length the body would have,
   * which the transport sends in place of the bytes. A body the transport could not send is kept,
   * so HEAD fails where GET would (a 500 over HTTP).
   */
  private static Response head(Response response) {
    int status = response.status();
    // A stream has no known length and its writer must not run: HEAD gets the head only.
    if (response.isStreaming() || status < 200 || status > 299 || status == 204 || status == 205) {
      return response.withoutBody();
    }
    var bytes = ResponseSerialization.bodyBytes(response.body());
    if (bytes == null) {
      return response;
    }
    return response.withoutBody().withHeader("Content-Length", Integer.toString(bytes.length));
  }

  private Response dispatch(
      Runtime published, Request request, ExecutionContext execution, BodyReader reader)
      throws Exception {
    if (request.body().length() > published.maxRequestBody()) {
      throw new PayloadTooLargeException();
    }
    // CONNECT requests a tunnel, which is not supported for any target (RFC 9110 15.6.2).
    if (request.method().equals("CONNECT")) {
      return Problems.response(501, execution.requestId());
    }
    var match = published.router().match(request);
    var streams =
        match != null
            && match.methodAllowed()
            && published.streamingRoutes().contains(match.route());
    // Direct in-memory calls and the test client can execute a streaming route over a buffered
    // request; the same hand-off gives the handler a reader in both embedded and live tests.
    var supplied = reader != null ? reader : streams ? BodyReader.of(request.body().bytes()) : null;
    DefaultContext context;
    Handler chain;
    if (match != null && match.methodAllowed()) {
      context =
          new DefaultContext(
              request, match, execution, published.codecs(), null, published.router(), supplied);
      chain = match.handler();
    } else {
      context =
          new DefaultContext(
              request,
              null,
              execution,
              published.codecs(),
              frameworkAnswer(published.router(), request, match, execution),
              published.router(),
              supplied);
      chain = published.unmatched();
    }
    // Read the immutable snapshot, never the synchronized live map: the request path must not
    // wait for the lifecycle monitor.
    RouteDoc doc =
        match != null && match.methodAllowed() ? published.docs().get(match.route()) : null;
    if (doc != null) {
      var body = doc.requestBody();
      if (body.isPresent()) {
        var contentType = request.header("Content-Type").orElse(null);
        if (contentType != null
            && !matchesMediaType(contentType, body.orElseThrow().mediaTypes())) {
          throw new UnsupportedMediaTypeException();
        }
      }
    }
    // The chain's outermost step encodes the response and maps exceptions; see ErrorBoundary.
    Response response = (Response) chain.handle(context);
    if (doc != null && !acceptable(request.header("Accept").orElse(null), doc, response.status())) {
      throw new NotAcceptableException();
    }
    return response;
  }

  /** Whether a concrete Content-Type is one of the media types an endpoint consumes. */
  private static boolean matchesMediaType(String contentType, List<String> accepted) {
    var actual = base(contentType);
    for (var allowed : accepted) {
      var candidate = base(allowed);
      if (candidate.equals("*/*")
          || candidate.equals(actual)
          || candidate.endsWith("/*")
              && actual.startsWith(candidate.substring(0, candidate.length() - 1))) {
        return true;
      }
    }
    return false;
  }

  /** Whether the request's Accept header admits any type the endpoint produces at this status. */
  private static boolean acceptable(String accept, RouteDoc doc, int status) {
    List<String> offered = List.of();
    for (var reply : doc.responses()) {
      if (reply.status() == status) {
        offered = reply.mediaTypes();
        break;
      }
    }
    if (offered.isEmpty()) {
      return true;
    }
    if (accept == null || accept.isBlank()) {
      return true;
    }
    for (var field : accept.split(",")) {
      var parts = field.split(";");
      var range = parts[0].trim().toLowerCase(Locale.ROOT);
      double q = 1;
      for (int i = 1; i < parts.length; i++) {
        var parameter = parts[i].trim();
        if (parameter.regionMatches(true, 0, "q=", 0, 2)) {
          try {
            q = Double.parseDouble(parameter.substring(2).trim());
          } catch (NumberFormatException invalid) {
            q = 0;
          }
        }
      }
      if (q <= 0) {
        continue;
      }
      for (var type : offered) {
        var concrete = base(type);
        if (range.equals("*/*")
            || range.equals(concrete)
            || range.endsWith("/*")
                && concrete.startsWith(range.substring(0, range.length() - 1))) {
          return true;
        }
      }
    }
    return false;
  }

  private static String base(String mediaType) {
    int end = mediaType.indexOf(';');
    return (end < 0 ? mediaType : mediaType.substring(0, end)).trim().toLowerCase(Locale.ROOT);
  }

  /** The router's own answer when no route serves the request method on its path. */
  private static Response frameworkAnswer(
      CompiledRouter router,
      Request request,
      CompiledRouter.Match match,
      ExecutionContext execution) {
    if (match == null) {
      // RFC 9110 15.6.2: a method the server does not recognize for any resource is 501.
      return Problems.response(
          router.recognizes(request.method()) ? 404 : 501, execution.requestId());
    }
    // OPTIONS *, or a routed path where no matching template registered OPTIONS: no handler runs.
    if (request.method().equals("OPTIONS")) {
      return Response.of(204, null).withHeader("Allow", match.allow());
    }
    return Problems.response(405, execution.requestId()).withHeader("Allow", match.allow());
  }

  @Override
  public State state() {
    return state;
  }

  @Override
  public void close() {
    List<Server> owned;
    List<Runnable> closing;
    Thread hook;
    RequestDispatcher execution;
    synchronized (this) {
      hook = shutdownHook;
      shutdownHook = null;
      closing = List.copyOf(closeActions);
      closeActions.clear();
      var published = runtime;
      runtime =
          published == null
              ? snapshot(null, null, Codecs.of(List.of()), null)
              : published.withoutRouter();
      execution = published == null ? null : published.execution();
      state = State.CLOSED;
      drainActions.clear();
      registrations.clear();
      root.middleware.clear();
      root.errors.clear();
      recognizedMethods.clear();
      notFoundHandler = null;
      methodNotAllowedHandler = null;
      notImplementedHandler = null;
      shapes.clear();
      streamPolicies.clear();
      streamingRoutes.clear();
      webSockets.clear();
      webSocketShapes.clear();
      owned = List.copyOf(listeners);
      listeners.clear();
    }
    // Stopping admission is global; each listener still drains its own running work before
    // its session closes and the shared dispatcher shuts its executors down.
    if (execution != null) {
      execution.retire();
    }
    for (var action : closing) {
      try {
        action.run();
      } catch (RuntimeException failure) {
        LOG.log(System.Logger.Level.WARNING, "A close action failed", failure);
      }
    }
    owned.forEach(Server::close);
    // An explicit close makes the hook unnecessary; the hook itself, or a JVM already shutting
    // down, must not unregister.
    if (hook != null && Thread.currentThread() != hook) {
      try {
        hooks.remove(hook);
      } catch (IllegalStateException shuttingDown) {
        /* The hook is running or due. */
      }
    }
  }

  private void requireState(State expected) {
    if (state != expected) {
      throw new IllegalStateException(
          "Expected application state " + expected + " but was " + state);
    }
  }
}
