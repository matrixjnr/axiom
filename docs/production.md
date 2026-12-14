---
title: Running in production
parent: Operations
nav_order: 1
---

# Running in production

Axiom is pre-1.0: it is usable in production when versions are pinned and the
pre-release policy below is accepted. This page covers what an operator must configure,
what the framework already guarantees, and what stays the application's or platform's
responsibility. `docs/releasing.md` covers publishing the artifacts; this page covers
running them.

## Runtime baseline

- **JDK 21 or newer.** Handlers run on virtual threads; blocking JDBC and file I/O are fine
  inside them.
- **Heap.** Bodies are bounded per listener (`maxInFlightBodyBytes`, 64 MiB by default) and
  per application (`maxRequestBody`, 1 MiB by default), so the live set is predictable. Size
  the heap for the application's own data plus those budgets, not for one thread per
  request.
- **File descriptors.** One socket per connection; a listener holds at most
  `maxConnections + maxLingeringConnections` (128 + 32 by default). Raise the OS limit above
  that and keep `maxConnections` at or above the application's admission capacity (active
  plus queued requests), or clients are refused before admission can queue them.
- **Linux native transports.** epoll and io_uring come from the optional Netty native
  artifacts; `AUTO` uses them when available and falls back to NIO. Behavior, limits and
  timeouts are identical, so this is a performance choice, not a correctness one
  ([HTTP listeners](http.md#native-transports)).

## Configuration

Axiom has no configuration file format or profiles. Settings are immutable values passed
to the application and its listeners, so the composition root reads the environment:

```java
var port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
var options = ListenerOptions.builder()
    .name("public")
    .maxConnections(Integer.getInteger("axiom.maxConnections", 128))
    .shutdownGrace(Duration.ofSeconds(Long.getLong("axiom.shutdownGraceSeconds", 5)))
    .build();
var server = app.listen(new InetSocketAddress(port), options);
```

Keep secrets (database credentials, JWT secrets, TLS passwords) in the platform's secret
store or the application's provider; nothing in core reads them. The
[programming model](programming-model.md#configuration-and-out-of-scope) has a fuller example.

## Listeners, TLS and proxies

- TLS is per listener (`TlsOptions`), including client certificates
  ([TLS](tls.md)). Terminate TLS at Axiom or at a proxy, not both without a reason.
- Behind a reverse proxy, the peer address is the proxy's. Use `TrustedProxies` from
  `axiom-security` before trusting `Forwarded` or `X-Forwarded-*` headers, and never trust
  them from an untrusted network.
- HTTP/2 is opt-in per listener (`http2(true)`); HTTP/1.1 is the default and is what most
  proxies use.

## The management listener

`app.management(ManagementOptions.of(port))` serves health probes and `/metrics` on a
separate listener. It runs no application route or middleware, so it must be protected by
the network:

- The default bind is loopback and a wildcard address is refused unless
  `allowWildcardBind(true)` is set. In Kubernetes, bind `0.0.0.0` deliberately and restrict
  the service (or use `podIP` probes).
- It has no authentication by design. Keep it on a private interface, or configure
  `ManagementOptions.Builder.tls(TlsOptions)` with client certificates
  ([Observability](observability.md#management-listener)).
- Probes: `/health/live` (liveness), `/health/ready` (readiness), `/health/startup`
  (startup). They are opaque statuses, which is exactly what orchestrators need.

## Kubernetes lifecycle

Axiom drains on shutdown: closing the listener stops accepting, lets in-flight exchanges
finish within `shutdownGrace` (5 s by default), sends `Connection: close`, and closes
lingering connections. `closeOnJvmShutdown` registers the JVM hook, so SIGTERM is enough.

```yaml
spec:
  terminationGracePeriodSeconds: 30
  containers:
    - name: api
      ports: [{name: http, containerPort: 8080}, {name: management, containerPort: 9090}]
      startupProbe:  {httpGet: {path: /health/startup, port: management}, periodSeconds: 2, failureThreshold: 30}
      livenessProbe: {httpGet: {path: /health/live, port: management}, periodSeconds: 10}
      readinessProbe: {httpGet: {path: /health/ready, port: management}, periodSeconds: 5}
```

Make `terminationGracePeriodSeconds` larger than `shutdownGrace` plus the slowest
allowed response, and remove the pod from the load balancer before it is terminated
(a `preStop` sleep of a few seconds is a common way).

## Capacity and limits

| Setting | Effect |
| --- | --- |
| `maxConnections`, `maxLingeringConnections` | Sockets per listener |
| `maxPipelinedRequests` | Outstanding requests per connection (8 by default) |
| `maxInFlightBodyBytes` | Request body bytes held per listener; must be at least `maxRequestBody` |
| `maxRequestBody` | Per-request body limit, 1 MiB by default, 64 MiB ceiling |
| `requestTimeout` / `requestTimeout(route, ...)` | Execution deadline, 10 s by default, per route if set |
| `streamPolicy` / `admissionPolicy` | Aggregate and per-route concurrency |

The transport refuses work before admission when a connection or body budget is exhausted
(503), and admission answers 503 or queues within its bounds. Watch those 503s together
with queue depth when sizing.

## Memory and startup tuning

Measured with an external harness on one shared Windows host (JDK 21, fixed 200 req/s,
4 connections, 15 s per workload). These are indicative, not a capacity claim or a
framework ranking: memory deltas are reliable, latency deltas are within noise. The
baseline was `-Xms64m -Xmx256m`.

| JVM setting | Startup | Idle RSS | RSS after load | plain p50/p95 µs | json p50/p95 µs |
| --- | --- | --- | --- | --- | --- |
| baseline | 0.91 s | 95.9 MiB | 129.1 MiB | 1771 / 3267 | 1543 / 2934 |
| `-Xms16m` | 0.84 s | 83.8 MiB | 105.1 MiB | 1820 / 3169 | 1552 / 2894 |
| `-Xms16m -Xmx128m` | 0.80 s | 83.7 MiB | 101.3 MiB | 1876 / 3197 | 1579 / 2955 |
| `+ -XX:+UseSerialGC` | 0.86 s | 79.2 MiB | 94.4 MiB | 1949 / 3088 | 1851 / 3055 |
| `+ ioThreads(2)` | 0.70 s | 80.9 MiB | 100.4 MiB | 1599 / 2451 | 1336 / 2360 |
| `+ AppCDS` (two runs) | 0.79–0.93 s | 75.1 MiB | – | – | – |

Native Memory Tracking at idle with the baseline showed 171 MiB committed: 64 MiB of
pinned heap (the `-Xms` floor), 54 MiB of G1 structures for a 256 MiB max heap, 13 MiB
of shared class space, 12 MiB of metaspace, 8 MiB of code and the rest malloc. The
framework is not what dominates; the JVM floor and GC bookkeeping are.

What this suggests:

- **Do not pin a large `-Xms`.** The default (a small initial heap) already gives
  ~12 MiB lower idle RSS and ~25 MiB after load than `-Xms64m`.
- **Size `-Xmx` to the application.** It also shrinks G1's committed structures.
- **Consider `-XX:+UseSerialGC` for small, latency-tolerant services**: the smallest
  footprint and fewest threads (25 versus 38–40), with some latency cost in this run.
- **Tune `ioThreads`.** The default is `max(2, processors)` for throughput-heavy
  deployments; low-to-moderate traffic did better with 2 in this run. Use the listener
  metrics to decide.
- **Netty allocator arenas made no measurable difference** here; don't tune them without
  evidence.
- **AppCDS cuts startup by roughly 25% and RSS by ~8 MiB** after a one-time archive
  generation (`-XX:ArchiveClassesAtExit=app.jsa`, then `-XX:SharedArchiveFile=app.jsa`).
  Regenerate the archive when the JDK or the application changes.

## Observability

- **Health:** `Health.builder(app).readiness("database", check)` (and `liveness`/`startup`) for
  probes that reflect real dependencies.
- **Metrics:** install a `Metrics` implementation (for example `MetricsRegistry` from
  `axiom-metrics`); `/metrics` serves Prometheus text from the management port. OTel and
  Micrometer adapters export through the application's own pipeline
  ([Observability](observability.md)).
- **Logs:** Axiom logs through `System.Logger`; configure the JDK logging backend
  (`logging.properties` or an SLF4J provider your application adds). Request IDs are
  returned in `X-Request-ID` and appear in problem responses, so they can be correlated
  with access logs your middleware writes.
- **Failures:** `app.failureLog(logger, level)` records 5xx failures with their request
  correlation.

## Data access

Pools, ORMs, transaction managers and migrations stay the application's
([JDBC](jdbc.md), [JPA](jpa.md), [JTA](jta.md)). Axiom bounds and scopes them per request;
it never closes a DataSource you supplied. Run migrations before starting the application.

## Versioning and support policy

Until 1.0, Axiom follows pre-1.0 SemVer: **minor releases may break source and binary
compatibility.** Every change is deliberate: the public API is recorded in `api/*.api`
baselines and `apiCheck` fails unreviewed changes, and `CHANGELOG.md` marks incompatible
entries. Pin an exact version in production and read the changelog before upgrading.

After 1.0 the promise is: no breaking changes in a major version, deprecations announced
in a minor release and removed no earlier than the next major, and the public API frozen
by the existing baseline gate. Until then:

- **Supported:** the latest published version on JDK 21+; fixes go to the latest line.
- **Tested:** Linux, macOS and Windows, with NIO everywhere and epoll/io_uring on Linux.
- **Not provided:** an LTS designation, backports to older lines, or a support contract.

## Upgrade procedure

1. Read `CHANGELOG.md` for incompatible entries and the limitation issues they link.
2. Upgrade in a branch, run `./gradlew check` (the API baseline catches binary changes).
3. Run the application's integration tests against the new version, then deploy with a
   rolling update and watch 5xx/503 rates and queue depth.

## Security checklist

- Pin dependency versions; `gradle/verification-metadata.xml` verifies every artifact.
- Keep the management port private, or mTLS it.
- Set body, connection and deadline limits for your workload; do not raise defaults blindly.
- Terminate TLS with modern protocols; Axiom defaults to TLS 1.2+ and ECDHE/AEAD suites.
- Supply your own pools and credentials; rotate secrets through the platform.
- Review `SECURITY.md` for the vulnerability reporting process.

## What remains the owner's or platform's responsibility

Publishing the release, protecting `v*` tags, configuring the `release` environment
reviewer and secrets, domain/DNS, monitoring and alerting backends, log aggregation,
database operations and backups, and load balancing. Nothing in Axiom replaces those.
