package dev.karadurmus.metergrid.sim;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import dev.karadurmus.metergrid.city.Anomaly;
import dev.karadurmus.metergrid.city.City;
import dev.karadurmus.metergrid.config.ServerProperties;
import dev.karadurmus.metergrid.detect.Detector;
import dev.karadurmus.metergrid.detect.Finding;
import dev.karadurmus.metergrid.detect.Snapshot;
import dev.karadurmus.metergrid.detect.Thresholds;
import dev.karadurmus.metergrid.evaluation.AlarmRecord;
import dev.karadurmus.metergrid.evaluation.Fault;
import dev.karadurmus.metergrid.evaluation.Scoring;
import dev.karadurmus.metergrid.window.Watermarks;
import dev.karadurmus.metergrid.window.Windows;

/**
 * Detection quality over many towns, each with its own registry, behaviour and faults, without broker and database.
 * Readings arrive in the order their gateways hear them; the production watermark, with the server's default settings,
 * decides when a window is judged, and what arrives later is not seen. Gateway buffering is left out: nothing is
 * overloaded here. The rules were shaped on seeds 1 to 11.
 *
 * <p>{@code java -cp ... dev.karadurmus.metergrid.sim.DetectorBench 12 31 [verbose | quality.json]}
 */
public final class DetectorBench {

    private static final long QUARTER = 900_000;
    private static final long HOUR = 3_600_000;
    private static final double SPEED = 180;
    private static final long STEP = (long) (250 * SPEED);

    public static void main(String[] args) throws IOException {
        Path json = args.length > 2 && args[2].endsWith(".json") ? Path.of(args[2]) : null;
        int first = Integer.parseInt(args[0]);
        int last = Integer.parseInt(args[1]);
        Map<Anomaly, Scoring.Tally> total = new HashMap<>();
        List<Double> precisions = new ArrayList<>();
        List<Double> recalls = new ArrayList<>();
        for (int seed = first; seed <= last; seed++) {
            Scoring.Report report = run(City.generate(seed), seed, args.length > 2 && json == null);
            report.byType().forEach((type, tally) -> total.merge(type, tally, Scoring.Tally::plus));
            precisions.add(report.total().precision());
            recalls.add(report.total().recall());
            System.out.printf(Locale.ROOT, "seed %d: precision %.3f recall %.3f%n", seed, report.total().precision(),
                    report.total().recall());
        }
        System.out.println("type     faults found correct repeat wrong false  precision recall delay_min");
        Scoring.Tally all = new Scoring.Tally(0, 0, 0, 0, 0, 0, 0);
        for (Anomaly type : Anomaly.values()) {
            Scoring.Tally t = total.get(type);
            all = all.plus(t);
            print(type.name(), t);
        }
        print("ALL", all);
        System.out.printf(Locale.ROOT, "range over seeds: precision %.3f..%.3f recall %.3f..%.3f%n",
                precisions.stream().mapToDouble(d -> d).min().orElse(0),
                precisions.stream().mapToDouble(d -> d).max().orElse(0),
                recalls.stream().mapToDouble(d -> d).min().orElse(0),
                recalls.stream().mapToDouble(d -> d).max().orElse(0));
        if (json != null) {
            write(json, first + "–" + last, total, all, precisions, recalls);
        }
    }

    /** The summary the demo shows. */
    private static void write(Path path, String seeds, Map<Anomaly, Scoring.Tally> total, Scoring.Tally all,
            List<Double> precisions, List<Double> recalls) throws IOException {
        List<String> rows = new ArrayList<>();
        for (Anomaly type : Anomaly.values()) {
            Scoring.Tally t = total.get(type);
            rows.add(String.format(Locale.ROOT, "{\"type\":\"%s\",\"faults\":%d,\"found\":%d,\"correct\":%d,"
                    + "\"wrongType\":%d,\"falseAlarms\":%d,\"delayMinutes\":%d}", type, t.faults(), t.found(),
                    t.correct(), t.wrongType(), t.falseAlarms(),
                    t.found() == 0 ? 0 : t.delayMillis() / 60_000 / t.found()));
        }
        Files.writeString(path, String.format(Locale.ROOT,
                "{\"seeds\":\"%s\",\"towns\":%d,\"rows\":[%s],\"precision\":%s,\"recall\":%s}%n", seeds,
                precisions.size(), String.join(",", rows), spread(all.precision(), precisions),
                spread(all.recall(), recalls)));
    }

    private static String spread(double overall, List<Double> each) {
        return String.format(Locale.ROOT, "[%.4f,%.4f,%.4f]", overall,
                each.stream().mapToDouble(d -> d).min().orElse(0), each.stream().mapToDouble(d -> d).max().orElse(0));
    }

    private static void print(String name, Scoring.Tally t) {
        System.out.printf(Locale.ROOT, "%-8s %6d %5d %7d %6d %5d %5d  %9.3f %6.3f %9.0f%n", name, t.faults(),
                t.found(), t.correct(), t.repeats(), t.wrongType(), t.falseAlarms(), t.precision(), t.recall(),
                t.found() == 0 ? 0 : t.delayMillis() / 60_000.0 / t.found());
    }

    private static Scoring.Report run(City city, int seed, boolean verbose) {
        long start = Instant.parse("2026-03-01T18:00:00Z").toEpochMilli();
        long faultsFrom = start + 6 * HOUR;
        long end = faultsFrom + 24 * HOUR;
        FaultPlan plan = new FaultPlan(seed, city, faultsFrom, end, true);
        Fleet fleet = new Fleet(seed, city, plan, start, QUARTER);
        ServerProperties server = new Binder(new MapConfigurationPropertySource())
                .bindOrCreate("grid.server", ServerProperties.class);
        AtomicLong wall = new AtomicLong();
        Watermarks watermarks = new Watermarks(city.gatewayCount(), server.watermarkDelay().toMillis(),
                server.sourceIdle().toMillis(), wall::get);
        Detector detector = new Detector(city, Thresholds.DEFAULT);
        Map<String, Long> open = new HashMap<>();
        List<AlarmRecord> alarms = new ArrayList<>();
        Map<Long, Snapshot> windows = new HashMap<>();
        PriorityQueue<Emission> onTheWay = new PriorityQueue<>(
                Comparator.comparingLong(e -> e.reading().gatewayMillis()));
        long produced = 0;
        long judged = start;
        // In steps of what 250 ms of running are, the closer's tick, at the speed the town is played.
        for (long now = start; now < end + 2 * HOUR; now += STEP) {
            while (start + produced * QUARTER < Math.min(now, end)) {
                onTheWay.addAll(fleet.interval(produced++).heard());
            }
            wall.set((long) ((now - start) / SPEED));
            while (!onTheWay.isEmpty() && onTheWay.peek().reading().gatewayMillis() <= now) {
                Emission e = onTheWay.poll();
                var r = e.reading();
                watermarks.observe(e.gateway(), r.eventMillis());
                long window = Math.floorDiv(r.eventMillis(), QUARTER) * QUARTER;
                if (window >= judged && !e.repeat()) {
                    windows.computeIfAbsent(window, w -> Snapshot.empty(w, city.deviceCount()))
                            .add(r.device(), r.rate(), r.register(), r.batteryMillivolts());
                }
            }
            long watermark = watermarks.current();
            for (; watermark != Watermarks.NONE && judged + QUARTER <= Windows.closableUntil(watermark, QUARTER);
                    judged += QUARTER) {
                Snapshot snapshot = windows.remove(judged);
                List<Finding> findings = detector.next(snapshot != null ? snapshot
                        : Snapshot.empty(judged, city.deviceCount()));
                if (findings == null) {
                    continue;
                }
                Map<String, Long> current = new HashMap<>();
                for (Finding f : findings) {
                    String key = f.type() + "/" + f.subject();
                    Long since = open.get(key);
                    if (since == null) {
                        since = judged + QUARTER;
                        alarms.add(new AlarmRecord(f.type(), f.subject(), since));
                    }
                    current.put(key, since);
                }
                open = current;
            }
        }
        Scoring.Report report = Scoring.score(plan.faults(), alarms, 2 * HOUR);
        if (verbose) {
            report.missed().forEach(i -> describe(city, "missed", plan.faults().get(i), start));
            report.alarms().stream().filter(j -> j.judgement() == Scoring.Judgement.FALSE).limit(40)
                    .forEach(j -> System.out.println("false " + j.alarm().type() + " " + j.alarm().subject() + " at "
                            + Instant.ofEpochMilli(j.alarm().openedMillis())
                            + (j.alarm().type().subject() == Anomaly.Subject.METER
                                    ? " " + city.kind(j.alarm().subject()) : "")));
        }
        return report;
    }

    private static void describe(City city, String what, Fault fault, long start) {
        System.out.println(what + " " + fault.type() + " " + fault.subject() + " from "
                + Instant.ofEpochMilli(fault.fromMillis())
                + (fault.type().subject() == Anomaly.Subject.METER ? " " + city.kind(fault.subject()) : ""));
    }
}
