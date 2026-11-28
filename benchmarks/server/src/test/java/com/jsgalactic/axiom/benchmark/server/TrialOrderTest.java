package com.jsgalactic.axiom.benchmark.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class TrialOrderTest {
  @Test
  void parsesDefaultBalancedSchedule() {
    var order = TrialOrder.parse(TrialOrder.DEFAULT);

    assertThat(order)
        .containsExactly(
            Variant.PLAIN,
            Variant.JSON,
            Variant.JSON,
            Variant.PLAIN,
            Variant.JSON,
            Variant.PLAIN,
            Variant.PLAIN,
            Variant.JSON);
    assertThat(TrialOrder.render(order)).isEqualTo("ABBABAAB");
  }

  @Test
  void parsesSingleAndCustomSchedules() {
    assertThat(TrialOrder.parse("A")).isEqualTo(List.of(Variant.PLAIN));
    assertThat(TrialOrder.parse("ba , ab"))
        .containsExactly(Variant.JSON, Variant.PLAIN, Variant.PLAIN, Variant.JSON);
    assertThat(TrialOrder.render(TrialOrder.parse("BA,AB"))).isEqualTo("BAAB");
  }

  @Test
  void rejectsUnknownLetters() {
    assertThatThrownBy(() -> TrialOrder.parse("AC"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("only A and B");
    assertThatThrownBy(() -> TrialOrder.parse("")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> TrialOrder.parse("A,,B")).isInstanceOf(IllegalArgumentException.class);
  }
}
