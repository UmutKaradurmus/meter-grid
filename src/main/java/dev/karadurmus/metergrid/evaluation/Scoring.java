package dev.karadurmus.metergrid.evaluation;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import dev.karadurmus.metergrid.city.Anomaly;

/**
 * Compares alarms with ground truth.
 *
 * <p>A fault is <em>found</em> when an alarm of its type names its subject between its start and {@code grace} after
 * its end. Each alarm is judged once: <em>correct</em> (the first that finds its fault), <em>repeat</em> (the same
 * fault raised again, neither right nor wrong), <em>wrong type</em> (a real problem, misnamed) or <em>false</em>.
 * Precision is correct over correct plus wrong type plus false; recall is found over all faults.
 */
public final class Scoring {

    public enum Judgement {
        CORRECT, REPEAT, WRONG_TYPE, FALSE
    }

    /** {@code fault} is the index into the faults, -1 for a false alarm. */
    public record Judged(AlarmRecord alarm, Judgement judgement, int fault) {
    }

    /** Counts for one anomaly type. {@code delayMillis} sums the delay from fault start to first correct alarm. */
    public record Tally(int faults, int found, int correct, int repeats, int wrongType, int falseAlarms,
            long delayMillis) {

        public double recall() {
            return faults == 0 ? Double.NaN : found / (double) faults;
        }

        public double precision() {
            int judged = correct + wrongType + falseAlarms;
            return judged == 0 ? Double.NaN : correct / (double) judged;
        }

        public Tally plus(Tally o) {
            return new Tally(faults + o.faults, found + o.found, correct + o.correct, repeats + o.repeats,
                    wrongType + o.wrongType, falseAlarms + o.falseAlarms, delayMillis + o.delayMillis);
        }
    }

    public record Report(Map<Anomaly, Tally> byType, List<Judged> alarms, List<Integer> missed) {

        public Tally total() {
            return byType.values().stream().reduce(new Tally(0, 0, 0, 0, 0, 0, 0), Tally::plus);
        }
    }

    private Scoring() {
    }

    public static Report score(List<Fault> faults, List<AlarmRecord> alarms, long graceMillis) {
        boolean[] found = new boolean[faults.size()];
        long[] delay = new long[faults.size()];
        List<Judged> judged = new ArrayList<>();
        List<AlarmRecord> inOrder = alarms.stream()
                .sorted((a, b) -> Long.compare(a.openedMillis(), b.openedMillis())).toList();
        for (AlarmRecord alarm : inOrder) {
            int same = match(faults, alarm, graceMillis, true);
            if (same >= 0) {
                judged.add(new Judged(alarm, found[same] ? Judgement.REPEAT : Judgement.CORRECT, same));
                if (!found[same]) {
                    delay[same] = alarm.openedMillis() - faults.get(same).fromMillis();
                }
                found[same] = true;
                continue;
            }
            int other = match(faults, alarm, graceMillis, false);
            judged.add(new Judged(alarm, other >= 0 ? Judgement.WRONG_TYPE : Judgement.FALSE, other));
        }
        Map<Anomaly, Tally> byType = new EnumMap<>(Anomaly.class);
        for (Anomaly type : Anomaly.values()) {
            byType.put(type, new Tally(0, 0, 0, 0, 0, 0, 0));
        }
        List<Integer> missed = new ArrayList<>();
        for (int i = 0; i < faults.size(); i++) {
            byType.merge(faults.get(i).type(), new Tally(1, found[i] ? 1 : 0, 0, 0, 0, 0, delay[i]), Tally::plus);
            if (!found[i]) {
                missed.add(i);
            }
        }
        for (Judged j : judged) {
            byType.merge(j.alarm().type(), new Tally(0, 0, j.judgement() == Judgement.CORRECT ? 1 : 0,
                    j.judgement() == Judgement.REPEAT ? 1 : 0, j.judgement() == Judgement.WRONG_TYPE ? 1 : 0,
                    j.judgement() == Judgement.FALSE ? 1 : 0, 0), Tally::plus);
        }
        return new Report(byType, List.copyOf(judged), List.copyOf(missed));
    }

    private static int match(List<Fault> faults, AlarmRecord alarm, long grace, boolean sameType) {
        for (int i = 0; i < faults.size(); i++) {
            Fault fault = faults.get(i);
            boolean type = sameType ? fault.type() == alarm.type()
                    : fault.type() != alarm.type() && fault.type().subject() == alarm.type().subject();
            if (type && fault.subject() == alarm.subject() && alarm.openedMillis() >= fault.fromMillis()
                    && alarm.openedMillis() <= fault.toMillis() + grace) {
                return i;
            }
        }
        return -1;
    }
}
