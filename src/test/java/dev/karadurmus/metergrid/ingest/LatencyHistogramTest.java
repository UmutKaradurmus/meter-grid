package dev.karadurmus.metergrid.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LatencyHistogramTest {

    @Test
    void everyValueFallsInABucketAtMostASixteenthAbove() {
        for (long value = 0; value < 2_000_000; value += 1 + value / 97) {
            long bound = LatencyHistogram.upperBound(LatencyHistogram.bucket(value));
            assertThat(bound).isBetween(value, value + value / 16);
        }
    }

    @Test
    void reportsQuantiles() {
        LatencyHistogram histogram = new LatencyHistogram();
        assertThat(histogram.quantile(0.99)).isZero();
        for (int millis = 1; millis <= 1000; millis++) {
            histogram.record(millis);
        }
        assertThat(histogram.quantile(0.5)).isBetween(500L, 531L);
        assertThat(histogram.quantile(0.99)).isBetween(990L, 1055L);
        histogram.reset();
        assertThat(histogram.count()).isZero();
    }
}
