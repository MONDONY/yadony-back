package com.yadony.api.ratings.reminder;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RatingReminderPropertiesTest {

    private static final Duration D1 = Duration.ofDays(1);
    private static final Duration D3 = Duration.ofDays(3);

    @Test
    void acceptsTheDefaults() {
        assertThatCode(() -> new RatingReminderProperties(false, List.of(D1, D3), 10, 20)).doesNotThrowAnyException();
    }

    @Test
    void rejectsAnInvalidWindow() {
        for (int[] w : new int[][] {{-1, 20}, {10, 25}, {20, 10}}) {
            assertThatThrownBy(() -> new RatingReminderProperties(true, List.of(D1, D3), w[0], w[1]))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsEmptyNonPositiveOrNonIncreasingDelays() {
        for (List<Duration> delays : List.of(List.<Duration>of(), List.of(Duration.ZERO, D3),
                List.of(D1.negated()), List.of(D3, D1), List.of(D1, D1))) {
            assertThatThrownBy(() -> new RatingReminderProperties(true, delays, 10, 20))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
