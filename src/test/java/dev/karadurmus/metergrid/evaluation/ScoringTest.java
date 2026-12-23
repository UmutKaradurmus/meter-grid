package dev.karadurmus.metergrid.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.evaluation.Scoring.Judgement;

/** The scorer decides the headline numbers, so single alarms are removed, repeated and moved here. */
class ScoringTest {

    private static final long HOUR = 3_600_000;

    private final List<Fault> faults = List.of(new Fault(Anomaly.STUCK, 1, 10 * HOUR, 30 * HOUR),
            new Fault(Anomaly.SPIKE, 2, 10 * HOUR, 14 * HOUR), new Fault(Anomaly.GATEWAY, 3, 12 * HOUR, 15 * HOUR),
            new Fault(Anomaly.LEAK, 4, 8 * HOUR, 30 * HOUR));

    private List<AlarmRecord> perfect() {
        return new ArrayList<>(faults.stream()
                .map(f -> new AlarmRecord(f.type(), f.subject(), f.fromMillis() + HOUR)).toList());
    }

    private Scoring.Report score(List<AlarmRecord> alarms) {
        return Scoring.score(faults, alarms, HOUR);
    }

    @Test
    void oneAlarmPerFaultIsPerfect() {
        Scoring.Tally total = score(perfect()).total();
        assertThat(total.recall()).isEqualTo(1);
        assertThat(total.precision()).isEqualTo(1);
        assertThat(total.delayMillis()).isEqualTo(4 * HOUR);
    }

    @Test
    void removingOneAlarmMissesExactlyThatFault() {
        List<AlarmRecord> alarms = perfect();
        alarms.remove(2);
        Scoring.Report report = score(alarms);
        assertThat(report.missed()).containsExactly(2);
        assertThat(report.total().found()).isEqualTo(3);
        assertThat(report.total().precision()).isEqualTo(1);
        assertThat(report.byType().get(Anomaly.GATEWAY).recall()).isZero();
    }

    @Test
    void repeatingAnAlarmIsCountedOnceAndAsARepeat() {
        List<AlarmRecord> alarms = perfect();
        alarms.add(new AlarmRecord(Anomaly.STUCK, 1, 20 * HOUR));
        Scoring.Tally total = score(alarms).total();
        assertThat(total.repeats()).isEqualTo(1);
        assertThat(total.correct()).isEqualTo(4);
        assertThat(total.found()).isEqualTo(4);
        assertThat(total.precision()).isEqualTo(1);
    }

    @Test
    void anAlarmForTheWrongSubjectIsFalseAndTheFaultStaysMissed() {
        List<AlarmRecord> alarms = perfect();
        alarms.set(0, new AlarmRecord(Anomaly.STUCK, 9, 11 * HOUR));
        Scoring.Report report = score(alarms);
        assertThat(report.total().falseAlarms()).isEqualTo(1);
        assertThat(report.missed()).containsExactly(0);
        assertThat(report.total().precision()).isEqualTo(0.75);
    }

    @Test
    void anAlarmBeforeTheFaultStartsOrAfterTheGraceIsFalse() {
        List<AlarmRecord> alarms = new ArrayList<>();
        alarms.add(new AlarmRecord(Anomaly.SPIKE, 2, 10 * HOUR - 1));
        alarms.add(new AlarmRecord(Anomaly.SPIKE, 2, 15 * HOUR + 1));
        assertThat(score(alarms).total().falseAlarms()).isEqualTo(2);
        assertThat(score(List.of(new AlarmRecord(Anomaly.SPIKE, 2, 15 * HOUR))).total().correct()).isEqualTo(1);
    }

    @Test
    void namingARealProblemWronglyIsReportedAsSuch() {
        Scoring.Report report = score(List.of(new AlarmRecord(Anomaly.SPIKE, 1, 11 * HOUR)));
        assertThat(report.alarms()).extracting(Scoring.Judged::judgement).containsExactly(Judgement.WRONG_TYPE);
        assertThat(report.missed()).hasSize(4);
    }

    /** Subject ids repeat across kinds: gateway 3 is not meter 3. */
    @Test
    void subjectsOfDifferentKindsNeverMatch() {
        Scoring.Report report = score(List.of(new AlarmRecord(Anomaly.STUCK, 3, 13 * HOUR)));
        assertThat(report.total().falseAlarms()).isEqualTo(1);
    }
}
