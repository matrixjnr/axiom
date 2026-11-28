package com.jsgalactic.axiom.benchmark.server;

/**
 * One retained load-generator observation.
 *
 * @param sequence request order within the trial
 * @param offsetNanos nanoseconds from the start of the measurement window
 * @param latencyMicros whole-request latency from send to completed response or error
 * @param status HTTP status, or -1 when no response was received
 * @param error error description, or null for a received response
 */
record Sample(long sequence, long offsetNanos, long latencyMicros, int status, String error) {}
