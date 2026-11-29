package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Checks the parsing of the Windows RSS output without starting PowerShell. */
class EnvironmentTest {
  @Test
  void parsesWorkingSetBytes() {
    assertThat(Environment.parseWorkingSet("134217728")).isEqualTo(134_217_728L);
    assertThat(Environment.parseWorkingSet("0")).isEqualTo(0L);
  }

  @Test
  void ignoresWhitespaceAndLineEndings() {
    assertThat(Environment.parseWorkingSet("  134217728 \r\n")).isEqualTo(134_217_728L);
    assertThat(Environment.parseWorkingSet("\t4096\n")).isEqualTo(4_096L);
  }

  @Test
  void rejectsGarbage() {
    assertThat(Environment.parseWorkingSet("garbage")).isNull();
    assertThat(Environment.parseWorkingSet("134217728 bytes")).isNull();
    assertThat(Environment.parseWorkingSet("12 345")).isNull();
  }

  @Test
  void rejectsNegativeAndNonNumericValues() {
    assertThat(Environment.parseWorkingSet("-1")).isNull();
    assertThat(Environment.parseWorkingSet("-4096")).isNull();
    assertThat(Environment.parseWorkingSet("999999999999999999999999999")).isNull();
  }

  @Test
  void rejectsNullAndEmptyInput() {
    assertThat(Environment.parseWorkingSet(null)).isNull();
    assertThat(Environment.parseWorkingSet("")).isNull();
    assertThat(Environment.parseWorkingSet(" \r\n")).isNull();
  }
}
