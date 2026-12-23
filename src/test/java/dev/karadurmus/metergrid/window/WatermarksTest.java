package dev.karadurmus.metergrid.window;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

class WatermarksTest {

    private final AtomicLong wall = new AtomicLong();
    private final Watermarks watermarks = new Watermarks(3, 100, 1_000, wall::get);

    @Test
    void isTheSlowestSourceMinusTheOutOfOrderness() {
        assertThat(watermarks.current()).isEqualTo(Watermarks.NONE);
        watermarks.observe(0, 5_000);
        watermarks.observe(1, 4_000);
        assertThat(watermarks.current()).isEqualTo(3_900);
    }

    @Test
    void aSourceThatWentQuietStopsHoldingItBack() {
        watermarks.observe(0, 5_000);
        watermarks.observe(1, 4_000);
        wall.set(1_500);
        watermarks.observe(0, 9_000);
        assertThat(watermarks.current()).isEqualTo(8_900);
    }

    @Test
    void neverMovesBackwards() {
        watermarks.observe(0, 5_000);
        assertThat(watermarks.current()).isEqualTo(4_900);
        watermarks.observe(2, 1_000);
        assertThat(watermarks.current()).isEqualTo(4_900);
        watermarks.observe(0, 2_000);
        assertThat(watermarks.current()).isEqualTo(4_900);
    }

    /** The closer may be busy for longer than the idle time: what arrived meanwhile must still count. */
    @Test
    void askingLongAfterEverybodyWentQuietStillSeesWhatArrivedLast() {
        watermarks.observe(0, 5_000);
        watermarks.current();
        wall.set(100);
        watermarks.observe(0, 8_000);
        wall.set(90_000);
        assertThat(watermarks.current()).isEqualTo(7_900);
    }

    @Test
    void windowsAreHalfOpen() {
        assertThat(Windows.start(899, 900)).isZero();
        assertThat(Windows.start(900, 900)).isEqualTo(900);
        assertThat(Windows.start(-1, 900)).isEqualTo(-900);
        assertThat(Windows.closableUntil(1_799, 900)).isEqualTo(900);
    }
}
