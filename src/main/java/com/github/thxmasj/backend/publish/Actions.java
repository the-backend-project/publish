package com.github.thxmasj.backend.publish;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.UUID;

/**
 * Reports to GitHub Actions, when the tool runs in a workflow: lines of the step summary, in
 * {@code $GITHUB_STEP_SUMMARY}, and outputs of the step, in {@code $GITHUB_OUTPUT}. Outside a workflow it reports
 * nothing.
 */
final class Actions {

  private final Path summary;
  private final Path output;

  private Actions(Path summary, Path output) {
    this.summary = summary;
    this.output = output;
  }

  static Actions of(Map<String, String> environment) {
    return new Actions(path(environment.get("GITHUB_STEP_SUMMARY")), path(environment.get("GITHUB_OUTPUT")));
  }

  void summary(String markdownLine) {
    append(summary, markdownLine + "\n");
  }

  /** Sets an output of the step, which may have several lines. */
  void output(String name, String value) {
    if (value.contains("\n")) {
      String delimiter = "EOF_" + UUID.randomUUID();
      append(output, name + "<<" + delimiter + "\n" + value + "\n" + delimiter + "\n");
    } else {
      append(output, name + "=" + value + "\n");
    }
  }

  private static void append(Path file, String text) {
    if (file == null) {
      return;
    }
    try {
      Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("Writing " + file, e);
    }
  }

  private static Path path(String value) {
    return value == null || value.isEmpty() ? null : Path.of(value);
  }
}
