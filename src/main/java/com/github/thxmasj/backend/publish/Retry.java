package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.function.Predicate;

/**
 * Tries an operation again when it fails in a way that passes, such as a registry that is busy, or ghcr.io, which
 * denies the first push of a new package while it sets the package up, after the layers are uploaded. Each attempt
 * waits longer than the one before: the delay, twice the delay, and so on.
 *
 * @param attempts how many times to try, at least 1
 * @param delay    how long to wait before the second attempt
 * @param log      where to say that an attempt failed
 */
record Retry(int attempts, Duration delay, PrintStream log) {

  /** What an operation does, which may fail with an I/O error. */
  @FunctionalInterface
  interface Operation<T> {
    T run() throws IOException;
  }

  Retry {
    if (attempts < 1) {
      throw new IllegalArgumentException("attempts must be at least 1");
    }
  }

  /**
   * Runs the operation, trying it again while it fails with an I/O error or an exception that {@code retryable}
   * accepts.
   */
  <T> T run(String what, Predicate<RuntimeException> retryable, Operation<T> operation) {
    for (int attempt = 1; ; attempt++) {
      try {
        return operation.run();
      } catch (IOException e) {
        if (attempt == attempts) {
          throw new UncheckedIOException(what + " failed " + attempts + " times", e);
        }
        waitAfter(what, attempt, e);
      } catch (RuntimeException e) {
        if (attempt == attempts || !retryable.test(e)) {
          throw e;
        }
        waitAfter(what, attempt, e);
      }
    }
  }

  private void waitAfter(String what, int attempt, Exception e) {
    Duration wait = delay.multipliedBy(attempt);
    log.println(what + " failed (" + e.getMessage() + "), trying again in " + wait.toSeconds() + " seconds");
    try {
      Thread.sleep(wait);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting to try " + what + " again", interrupted);
    }
  }
}
