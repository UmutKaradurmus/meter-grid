package dev.karadurmus.metergrid.reading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReadingCodecTest {

    private static final long NOW = 1_772_400_000_000L;
    private final ReadingCodec codec = new ReadingCodec(100, 3_600_000);

    @Test
    void roundTrips() throws InvalidReadingException {
        Reading reading = new Reading(7, 42, NOW, NOW + 1500, 123_456, -350, 3600, 99);
        Publication publication = new Publication(reading, 5, 6);
        assertThat(codec.decode(ReadingCodec.encode(publication))).isEqualTo(publication);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "hello", "1,2,3", "7,42,1772400000000,1772400000000,1,1,0,0,9,1,1",
            "7,,1772400000000,1772400000000,1,1,0,0,1,1", "7,42,1772400000000,1772400000000,1,1-,0,0,1,1",
            "700,42,1772400000000,1772400000000,1,1,0,0,1,1", "-1,42,1772400000000,1772400000000,1,1,0,0,1,1",
            "7,42,0,1772400000000,1,1,0,0,1,1", "7,42,1772400000000,1772400000000,-5,1,0,0,1,1",
            "7,42,1772400000000,1772400000000,1,999999999,0,0,1,1", "7,42,1772400000000,1772400000000,1,1,20000,0,1,1",
            "7,42,1772400000000,1772400000000,1,1,0,9999999999999999999,1,1",
            "7,42,1772410000000,1772400000000,1,1,0,0,1,1", "7;DROP TABLE reading" })
    void refusesWhatTheDatabaseShouldNeverSee(String payload) {
        assertThatThrownBy(() -> codec.decode(payload.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(InvalidReadingException.class);
    }

    @Test
    void refusesOversizedPayloads() {
        assertThatThrownBy(() -> codec.decode(new byte[10_000])).hasMessage("too long");
    }

    /** Old readings are late data, not garbage: only a clock running ahead is refused. */
    @Test
    void acceptsALongDelayedReading() throws InvalidReadingException {
        Reading late = new Reading(7, 1, NOW - 86_400_000, NOW, 1, 1, 0, 0);
        assertThat(codec.decode(ReadingCodec.encode(new Publication(late, 1, 1))).reading()).isEqualTo(late);
    }

    @Test
    void refusesASequenceNumberNoMeterCouldReach() {
        byte[] bytes = ("7," + ReadingCodec.MAX_SEQ + ",1772400000000,1772400000000,1,1,0,0,1,1")
                .getBytes(StandardCharsets.US_ASCII);
        assertThatThrownBy(() -> codec.decode(bytes)).hasMessageContaining("sequence out of range");
    }

    /** A refused reading was still a publication, and has to be confirmed as one. */
    @Test
    void saysWhichPublicationARefusedReadingCameIn() {
        byte[] bytes = "700,1,1772400000000,1772400000000,1,1,0,0,55,9".getBytes(StandardCharsets.US_ASCII);
        assertThatThrownBy(() -> codec.decode(bytes))
                .isInstanceOfSatisfying(InvalidReadingException.class, e -> {
                    assertThat(e.session()).isEqualTo(55);
                    assertThat(e.pid()).isEqualTo(9);
                });
    }
}
