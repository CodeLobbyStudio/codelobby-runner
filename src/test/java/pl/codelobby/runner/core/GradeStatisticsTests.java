package pl.codelobby.runner.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;

class GradeStatisticsTests {

    private static long seconds(double value) {
        return (long) (value * 1_000_000_000L);
    }

    @Test
    void beforeAnyGradeItReportsTheDefault() {
        assertThat(new GradeStatistics(true).secondsPerGrade()).isEqualTo(GradeStatistics.DEFAULT_SECONDS);
    }

    @Test
    void quietGradesAreScaledToABusyEngineUntilBusyGradesAreMeasured() {
        var statistics = new GradeStatistics(true);
        for (int i = 0; i < 4; i++) statistics.record(seconds(8), false);
        assertThat(statistics.secondsPerGrade()).isCloseTo(12.0, offset(0.001));
        for (int i = 0; i < 5; i++) statistics.record(seconds(14), true);
        // Five busy grades are enough: the estimate is what a busy engine really takes.
        assertThat(statistics.secondsPerGrade()).isCloseTo(14.0, offset(0.001));
        assertThat(statistics.samples()).isEqualTo(9);
    }

    @Test
    void aSingleSlotNeverRunsNextToAnotherGradeSoNothingIsScaled() {
        var statistics = new GradeStatistics(false);
        statistics.record(seconds(8), false);
        assertThat(statistics.secondsPerGrade()).isCloseTo(8.0, offset(0.001));
    }
}
