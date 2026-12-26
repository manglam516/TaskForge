package com.taskforge.analytics;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import com.taskforge.api.Problem;
import org.junit.jupiter.api.Test;

import static com.taskforge.analytics.AnalyticsController.*;
import static org.assertj.core.api.Assertions.*;

class WindowTest {
    @Test
    void acceptsLimitsAndRejectsReversedAndOversizedWindows() {
        var start = Instant.EPOCH;
        for (var bucket : Bucket.values()) {
            var end = start.plus(bucket == Bucket.HOUR ? 14 : 90, ChronoUnit.DAYS);
            assertThat(new Window(start, end, bucket).to()).isEqualTo(end);
            assertThatThrownBy(() -> new Window(start, end.plusNanos(1), bucket)).isInstanceOf(Problem.class);
            assertThatThrownBy(() -> new Window(end, start, bucket)).isInstanceOf(Problem.class);
            assertThatThrownBy(() -> new Window(start, start, bucket)).isInstanceOf(Problem.class);
        }
    }
}
