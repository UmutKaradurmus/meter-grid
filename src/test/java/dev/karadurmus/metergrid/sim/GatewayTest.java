package dev.karadurmus.metergrid.sim;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import dev.karadurmus.metergrid.reading.Reading;

class GatewayTest {

    private static final int PARENT = 99;
    private final Gateway gateway = new Gateway(3, e -> e.reading().device() >= PARENT);

    private static Emission of(int device) {
        return of(device, 0);
    }

    private static Emission of(int device, long seq) {
        return new Emission(0, new Reading(device, seq, 0, 0, 0, 0, 0, 0), false);
    }

    private static int device(Emission e) {
        return e.reading().device();
    }

    private void fill(int readings) {
        for (int d = 0; d < readings; d++) {
            gateway.offer(of(d));
        }
    }

    @Test
    void numbersItsPublicationsAndSendsNoMoreThanTheCreditUnconfirmed() {
        fill(3);
        assertThat(gateway.take(2, true).pid()).isEqualTo(1);
        assertThat(gateway.take(2, true).pid()).isEqualTo(2);
        assertThat(gateway.take(2, true)).isNull();
        gateway.confirmed(1, 1);
        assertThat(gateway.take(2, true).pid()).isEqualTo(3);
        assertThat(gateway.outstanding()).isEqualTo(2);
    }

    @Test
    void hearingTheSameCountAgainFreesNothing() {
        fill(3);
        gateway.take(2, true);
        gateway.take(2, true);
        gateway.confirmed(1, 1);
        gateway.take(2, true);
        gateway.confirmed(1, 1);
        gateway.confirmed(1, 0);
        assertThat(gateway.outstanding()).isEqualTo(2);
    }

    @Test
    void ignoresTheCreditWhenFlowControlIsOff() {
        fill(3);
        for (int i = 0; i < 3; i++) {
            assertThat(gateway.take(1, false)).isNotNull();
        }
    }

    @Test
    void shedsTheOldestOrdinaryReadingWhenFullAndKeepsTheParent() {
        assertThat(gateway.offer(of(PARENT))).isNull();
        gateway.offer(of(1));
        gateway.offer(of(2));
        assertThat(device(gateway.offer(of(3)))).isEqualTo(1);
        assertThat(gateway.buffered()).isEqualTo(3);
        assertThat(device(gateway.take(10, true))).isEqualTo(PARENT);
    }

    /** Parents alone must not make the buffer grow: an older cumulative reading gives way to a newer one. */
    @Test
    void staysBoundedWhenEverythingInItIsAParent() {
        gateway.offer(of(PARENT, 0));
        gateway.offer(of(PARENT + 1, 0));
        gateway.offer(of(PARENT, 1));
        for (int seq = 2; seq < 50; seq++) {
            Emission shed = gateway.offer(of(PARENT, seq));
            assertThat(device(shed)).isEqualTo(PARENT);
            assertThat(shed.reading().seq()).isEqualTo(seq - 2L);
            assertThat(gateway.buffered()).isEqualTo(3);
        }
    }

    @Test
    void aRefusedPublishKeepsItsNumberAndItsPlaceInTheWindow() {
        fill(3);
        Emission first = gateway.take(1, true);
        gateway.giveBack(first);
        assertThat(gateway.outstanding()).isEqualTo(1);
        assertThat(gateway.take(1, true)).isSameAs(first);
        assertThat(gateway.take(1, true)).isNull();
    }

    /**
     * The bound at every step: written off, sent anew, and then the old publications turn up, confirmed late or
     * refused late. Neither may free a current place, make a retry of a dead number or drive a count below zero.
     */
    @Test
    void nothingAboutAWrittenOffPublicationTouchesTheWindowAgain() {
        Gateway wide = new Gateway(100, e -> false);
        for (int d = 0; d < 6; d++) {
            wide.offer(of(d));
        }
        Emission first = wide.take(2, true);
        Emission second = wide.take(2, true);
        bounded(wide, 2);
        assertThat(wide.writeOff()).isEqualTo(2);
        assertThat(wide.outstanding()).isZero();
        assertThat(wide.writtenOff()).isEqualTo(2);
        Emission third = wide.take(2, true);
        assertThat(third.session()).isGreaterThan(first.session());
        wide.take(2, true);
        bounded(wide, 2);

        wide.confirmed(first.session(), 2);
        bounded(wide, 2);
        assertThat(wide.outstanding()).isEqualTo(2);
        assertThat(wide.giveBack(second)).as("given up, not queued again").isSameAs(second);
        bounded(wide, 2);
        assertThat(wide.outstanding()).isEqualTo(2);
        assertThat(wide.take(2, true)).isNull();
        assertThat(wide.writeOff()).isEqualTo(2);
        assertThat(wide.outstanding()).isZero();
        assertThat(wide.buffered()).isEqualTo(2);
    }

    /** A write-off while something waits to be sent again: it never reached the broker, so it is sent, not lost. */
    @Test
    void aWriteOffSendsWhatTheBrokerNeverHadUnderANewNumber() {
        fill(3);
        Emission first = gateway.take(2, true);
        gateway.take(2, true);
        gateway.giveBack(first);
        assertThat(gateway.writeOff()).isEqualTo(1);
        Emission again = gateway.take(2, true);
        assertThat(again.reading()).isEqualTo(first.reading());
        assertThat(again.session()).isGreaterThan(first.session());
        assertThat(gateway.writeOff()).isGreaterThanOrEqualTo(0);
    }

    private static void bounded(Gateway gateway, int credit) {
        assertThat(gateway.outstanding()).isBetween(0L, (long) credit);
    }

    /** What waits to be sent again takes room in the same buffer. */
    @Test
    void refusedPublishesCountAgainstTheCapacity() {
        fill(3);
        Emission first = gateway.take(10, true);
        Emission second = gateway.take(10, true);
        for (int d = 10; d < 13; d++) {
            gateway.offer(of(d));
        }
        gateway.giveBack(first);
        assertThat(gateway.buffered()).isLessThanOrEqualTo(3);
        gateway.giveBack(second);
        assertThat(gateway.buffered()).isLessThanOrEqualTo(3);
    }
}
