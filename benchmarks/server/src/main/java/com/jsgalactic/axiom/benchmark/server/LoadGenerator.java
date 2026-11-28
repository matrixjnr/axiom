package com.jsgalactic.axiom.benchmark.server;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Constant offered-rate client, equivalent in shape to a constant-rate HTTP load generator.
 *
 * <p>A single fixed-rate scheduler emits one request every {@code 1/rate} seconds. Each request
 * runs on a virtual thread and is bounded by a permit, which is the connection ceiling. Late ticks
 * and skipped requests are counted so a saturated generator is visible instead of being mistaken
 * for a server result. Warmup observations are counted separately from retained measurements.
 */
final class LoadGenerator {
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  private static final long DRAIN_TIMEOUT_SECONDS = 30;

  private LoadGenerator() {}

  /**
   * Drives the target at the configured fixed rate for the warmup and measurement windows.
   *
   * @param base base URL of the target
   * @param variant variant whose route is requested
   * @param options validated harness options
   * @return retained samples and client-side accounting
   * @throws InterruptedException if the calling thread is interrupted while waiting for the run
   */
  static Result run(URI base, Variant variant, Options options) throws InterruptedException {
    long interval = TimeUnit.SECONDS.toNanos(1) / options.rate();
    long warmupNanos = options.warmup().toNanos();
    long totalNanos = warmupNanos + options.duration().toNanos();
    long start = System.nanoTime();

    List<Sample> samples = Collections.synchronizedList(new ArrayList<>());
    List<Future<?>> futures = Collections.synchronizedList(new ArrayList<>());
    var scheduled = new AtomicLong();
    var overruns = new AtomicLong();
    var warmupCompleted = new AtomicLong();
    var sequence = new AtomicLong();
    var inFlight = new AtomicInteger();
    var peak = new AtomicInteger();
    var saturation = new AtomicLong();
    var interrupted = new AtomicBoolean();
    var permits = new Semaphore(options.connections());
    var requestTimeout = Duration.ofMillis(options.timeoutMillis());
    var client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .build();
    ScheduledExecutorService ticker =
        Executors.newSingleThreadScheduledExecutor(runnable -> {
          var thread = new Thread(runnable, "benchmark-fixed-rate-ticker");
          thread.setDaemon(true);
          return thread;
        });

    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var tickFuture =
          ticker.scheduleAtFixedRate(
              () -> {
                long expected = (System.nanoTime() - start) / interval + 1;
                long actual = scheduled.incrementAndGet();
                if (actual < expected) {
                  overruns.addAndGet(expected - actual);
                }
                futures.add(
                    executor.submit(() ->
                        issue(
                            base,
                            variant,
                            client,
                            permits,
                            requestTimeout,
                            start,
                            warmupNanos,
                            samples,
                            warmupCompleted,
                            sequence,
                            inFlight,
                            peak,
                            saturation)));
              },
              0,
              interval,
              TimeUnit.NANOSECONDS);
      var stop = new CompletableFuture<Void>();
      var stopFuture = ticker.schedule(() -> stop.complete(null), totalNanos, TimeUnit.NANOSECONDS);
      try {
        stop.join();
      } catch (CompletionException e) {
        interrupted.set(true);
      }
      tickFuture.cancel(false);
      stopFuture.cancel(false);
      ticker.shutdownNow();
      ticker.awaitTermination(2, TimeUnit.SECONDS);
      List<Future<?>> pending;
      synchronized (futures) {
        pending = List.copyOf(futures);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DRAIN_TIMEOUT_SECONDS);
      for (Future<?> future : pending) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          interrupted.set(true);
          break;
        }
        try {
          future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          interrupted.set(true);
          break;
        } catch (ExecutionException e) {
          // The task records its own errors as samples, so this is a harness failure.
          interrupted.set(true);
        } catch (TimeoutException e) {
          interrupted.set(true);
          break;
        }
      }
    } finally {
      ticker.shutdownNow();
    }
    return new Result(
        List.copyOf(samples),
        warmupCompleted.get(),
        scheduled.get(),
        overruns.get(),
        saturation.get(),
        peak.get(),
        interrupted.get());
  }

  private static void issue(
      URI base,
      Variant variant,
      HttpClient client,
      Semaphore permits,
      Duration requestTimeout,
      long start,
      long warmupNanos,
      List<Sample> samples,
      AtomicLong warmupCompleted,
      AtomicLong sequence,
      AtomicInteger inFlight,
      AtomicInteger peak,
      AtomicLong saturation) {
    if (!permits.tryAcquire()) {
      saturation.incrementAndGet();
      return;
    }
    int current = inFlight.incrementAndGet();
    peak.accumulateAndGet(current, Math::max);
    long offset = System.nanoTime() - start;
    long requestStart = System.nanoTime();
    int status = -1;
    String error = null;
    try {
      var request =
          HttpRequest.newBuilder(base.resolve(variant.path()))
              .timeout(requestTimeout)
              .GET()
              .build();
      var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
      status = response.statusCode();
    } catch (Throwable t) {
      error = describe(t);
    } finally {
      inFlight.decrementAndGet();
      permits.release();
    }
    long latencyMicros = (System.nanoTime() - requestStart) / 1_000;
    if (offset >= warmupNanos) {
      samples.add(
          new Sample(
              sequence.incrementAndGet(), offset - warmupNanos, latencyMicros, status, error));
    } else {
      warmupCompleted.incrementAndGet();
    }
  }

  private static String describe(Throwable t) {
    String message = t.getMessage() == null ? "" : ": " + t.getMessage().replace('\n', ' ');
    String result = t.getClass().getSimpleName() + message;
    return result.length() > 200 ? result.substring(0, 200) : result;
  }

  /**
   * Outcome of one driven interval.
   *
   * @param samples retained measurement-window samples
   * @param warmupCompleted requests completed during warmup
   * @param scheduled fixed-rate ticks emitted
   * @param overruns ticks that arrived at least one interval late
   * @param saturationRejections requests skipped because every permit was held
   * @param peakInFlight largest concurrent in-flight count
   * @param interrupted whether the run was cut short while draining
   */
  record Result(
      List<Sample> samples,
      long warmupCompleted,
      long scheduled,
      long overruns,
      long saturationRejections,
      int peakInFlight,
      boolean interrupted) {}
}
