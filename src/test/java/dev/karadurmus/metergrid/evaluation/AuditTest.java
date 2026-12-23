package dev.karadurmus.metergrid.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.BiPredicate;

import org.junit.jupiter.api.Test;

/** The audit decides whether "nothing was lost" may be said, so it is broken on purpose here. */
class AuditTest {

    private static final int DEVICES = 50;
    private static final int SEQS = 40;

    private static Audit audit(BiPredicate<Integer, Integer> store) {
        Audit audit = new Audit(DEVICES);
        for (int d = 0; d < DEVICES; d++) {
            for (int s = 0; s < SEQS; s++) {
                audit.expect(d, s);
                if (store.test(d, s)) {
                    audit.stored(d, s);
                }
            }
        }
        return audit;
    }

    @Test
    void acceptsAnExactCopy() {
        Audit.Result result = audit((d, s) -> true).result();
        assertThat(result.clean()).isTrue();
        assertThat(result.expected()).isEqualTo(DEVICES * SEQS).isEqualTo(result.stored());
    }

    @Test
    void reportsOneRemovedReadingAndOnlyThat() {
        Audit.Result result = audit((d, s) -> !(d == 17 && s == SEQS - 1)).result();
        assertThat(result.missing()).isEqualTo(1);
        assertThat(result.duplicated()).isZero();
        assertThat(result.unexpected()).isZero();
        assertThat(result.examples()).containsExactly("missing 17/39");
    }

    @Test
    void reportsASkippedSequenceInTheMiddle() {
        Audit.Result result = audit((d, s) -> !(d == 0 && (s == 7 || s == 8))).result();
        assertThat(result.missing()).isEqualTo(2);
        assertThat(result.examples()).containsExactly("missing 0/7", "missing 0/8");
    }

    @Test
    void reportsAReadingStoredTwice() {
        Audit audit = audit((d, s) -> true);
        audit.stored(3, 4);
        assertThat(audit.result().duplicated()).isEqualTo(1);
        assertThat(audit.result().missing()).isZero();
        assertThat(audit.result().examples()).containsExactly("stored twice 3/4");
    }

    @Test
    void aLossAndADuplicateDoNotCancelOut() {
        Audit audit = audit((d, s) -> !(d == 1 && s == 1));
        audit.stored(2, 2);
        Audit.Result result = audit.result();
        assertThat(result.stored()).isEqualTo(result.expected() - 1);
        assertThat(result.missing()).isEqualTo(1);
        assertThat(result.duplicated()).isEqualTo(1);
        assertThat(result.clean()).isFalse();
    }

    /** A shed repeat of a reading that did arrive is not a lost reading; shedding every copy of one is. */
    @Test
    void countsAReadingAsShedOnlyIfNoCopyOfItGotThrough() {
        Audit audit = audit((d, s) -> true);
        audit.shed(1, 1);
        audit.shed(1, SEQS);
        audit.shed(1, SEQS);
        audit.shed(2, SEQS);
        assertThat(audit.readingsShed()).isEqualTo(2);
        assertThat(audit.result().clean()).isTrue();
    }

    @Test
    void reportsAReadingNobodySent() {
        Audit audit = audit((d, s) -> true);
        audit.stored(3, SEQS);
        assertThat(audit.result().unexpected()).isEqualTo(1);
    }
}
