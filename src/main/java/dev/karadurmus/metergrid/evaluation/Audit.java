package dev.karadurmus.metergrid.evaluation;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Reading-by-reading reconciliation: what the meters' readings should have become against what the database holds.
 * Counting is not enough, because one lost and one stored twice cancel out, so every {@code (device, seq)} is checked.
 * Sequences are dense per device, which makes the expectation a pair of bit sets.
 */
public final class Audit {

    private final BitSet[] expected;
    private final BitSet[] seen;
    private final BitSet[] discarded;
    private long duplicates;
    private long unexpected;
    private final List<String> examples = new ArrayList<>();

    public record Result(long expected, long stored, long missing, long duplicated, long unexpected,
            List<String> examples) {

        public boolean clean() {
            return missing == 0 && duplicated == 0 && unexpected == 0;
        }
    }

    public Audit(int devices) {
        expected = new BitSet[devices];
        seen = new BitSet[devices];
        discarded = new BitSet[devices];
        for (int i = 0; i < devices; i++) {
            expected[i] = new BitSet();
            seen[i] = new BitSet();
            discarded[i] = new BitSet();
        }
    }

    /** A reading that must end up stored: published by a gateway and accepted by the broker. */
    public void expect(int device, long seq) {
        expected[device].set((int) seq);
    }

    /** A message of this reading that a gateway discarded to stay within its buffer. */
    public void shed(int device, long seq) {
        discarded[device].set((int) seq);
    }

    /** Readings that were lost to shedding: discarded, and no other message of them ever got through. */
    public long readingsShed() {
        long lost = 0;
        for (int device = 0; device < expected.length; device++) {
            BitSet gone = (BitSet) discarded[device].clone();
            gone.andNot(expected[device]);
            lost += gone.cardinality();
        }
        return lost;
    }

    /** A reading that the database holds, once per row. */
    public void stored(int device, long seq) {
        if (!expected[device].get((int) seq)) {
            unexpected++;
            example("unexpected", device, seq);
        } else if (seen[device].get((int) seq)) {
            duplicates++;
            example("stored twice", device, seq);
        } else {
            seen[device].set((int) seq);
        }
    }

    public Result result() {
        long total = 0;
        long stored = 0;
        long missing = 0;
        List<String> all = new ArrayList<>(examples);
        for (int device = 0; device < expected.length; device++) {
            total += expected[device].cardinality();
            stored += seen[device].cardinality();
            BitSet gap = (BitSet) expected[device].clone();
            gap.andNot(seen[device]);
            missing += gap.cardinality();
            for (int seq = gap.nextSetBit(0); seq >= 0 && all.size() < 20; seq = gap.nextSetBit(seq + 1)) {
                all.add("missing " + device + "/" + seq);
            }
        }
        return new Result(total, stored, missing, duplicates, unexpected, List.copyOf(all));
    }

    private void example(String what, int device, long seq) {
        if (examples.size() < 10) {
            examples.add(what + " " + device + "/" + seq);
        }
    }
}
