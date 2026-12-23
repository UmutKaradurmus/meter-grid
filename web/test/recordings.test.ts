import { describe, expect, it } from 'vitest';
import { cityLoadKw, levels, METERS, Town, watts, type Day, type Overload, type Quality } from '../src/model';
import { stories } from '../src/panel';
import dayJson from '../src/recordings/day.json';
import offJson from '../src/recordings/overload-off.json';
import onJson from '../src/recordings/overload-on.json';
import qualityJson from '../src/recordings/quality.json';

const day = dayJson as unknown as Day;
const [on, off] = [onJson, offJson] as unknown as [Overload, Overload];
const quality = qualityJson as unknown as Quality;
const town = new Town(day.city);

describe('the recorded day', () => {
  it('has a frame for every quarter of an hour, in order', () => {
    expect(day.frames).toHaveLength(96);
    day.frames.forEach((f, i) => expect(f.time).toBe(day.start + i * day.step));
    expect(levels(day.frames[0]!)).toHaveLength(day.city.buildings.length);
    expect(cityLoadKw(day.frames[80]!)).toBeGreaterThan(cityLoadKw(day.frames[12]!));
  });

  it('rebuilds the same registry as the server', () => {
    const meters = town.places.reduce((n, p) => n + METERS[p.type]![0] + METERS[p.type]![1], 0);
    expect(meters).toBe(day.city.meters);
    expect(town.placeOfMeter(day.city.meters - 1)?.id).toBe(day.city.buildings.length - 1);
    expect(watts(0)).toBeNaN();
    expect(watts(255)).toBe(4000);
  });

  it('keeps books that add up, reading by reading', () => {
    const b = day.books!;
    expect(b.missing).toBe(0);
    expect(b.duplicated).toBe(0);
    expect(b.unexpected).toBe(0);
    expect(b.published + b.radioLost + b.shed).toBe(b.produced + b.repeats);
    expect(b.audited + b.radioLost + b.readingsShed).toBe(b.produced);
    expect(b.ledger.deliveries + b.brokerDropped).toBe(b.published);
    expect(b.ledger.stored + b.ledger.duplicate + b.ledger.tooLate + b.ledger.rejected).toBe(b.ledger.deliveries);
  });

  it('scores what it shows', () => {
    const found = day.score.reduce((n, r) => n + r.found, 0);
    expect(found).toBe(day.faults.filter((f) => f.found).length);
    expect(day.score.reduce((n, r) => n + r.faults, 0)).toBe(day.faults.length);
    expect(day.score.reduce((n, r) => n + r.correct, 0)).toBe(day.alarms.filter((a) => a.judgement === 'CORRECT').length);
    expect(day.score.reduce((n, r) => n + r.falseAlarms, 0)).toBe(day.alarms.filter((a) => a.judgement === 'FALSE').length);
  });

  it('can tell its three stories and draw every listed meter', () => {
    expect(stories(day, town).map((s) => s.kind)).toEqual(['theft', 'leak', 'gateway']);
    for (const alarm of day.alarms.filter((a) => !['THEFT', 'LEAK', 'GATEWAY'].includes(a.type))) {
      expect(day.series[alarm.subject]?.rate, String(alarm.subject)).toHaveLength(96);
    }
  });
});

describe('the overload experiment', () => {
  it('stalls the database for at least three minutes', () => {
    expect(Math.min(on.disturbedSeconds, off.disturbedSeconds)).toBeGreaterThanOrEqual(180);
  });

  it('never has more unconfirmed than the credit allows, at any recorded second', () => {
    expect(on.limit).toBe(1000 * day.city.gateways);
    for (const sample of on.samples) expect(sample.outstanding, String(sample.second)).toBeLessThanOrEqual(on.limit);
    expect(Math.max(...off.samples.map((s) => s.outstanding))).toBeGreaterThan(off.limit);
  });

  it('accounts for every reading in both runs', () => {
    for (const run of [on, off]) expect(run.audited + run.radioLost + run.readingsShed).toBe(run.produced);
  });

  it('loses nothing silently with the credit window, and says what it shed', () => {
    expect(on.credit).toBe(true);
    expect(on.brokerDropped).toBe(0);
    expect(on.missing).toBe(0);
    expect(on.duplicated).toBe(0);
    expect(on.published).toBeGreaterThan(on.audited);
  });

  it('shows the broker discarding without it', () => {
    expect(off.credit).toBe(false);
    expect(off.brokerDropped).toBeGreaterThan(0);
    expect(off.missing).toBeGreaterThan(0);
    expect(off.missing).toBeLessThanOrEqual(off.brokerDropped);
  });
});

describe('the quality over unseen towns', () => {
  it('is consistent with its own counts', () => {
    const found = quality.rows.reduce((n, r) => n + r.found, 0);
    const faults = quality.rows.reduce((n, r) => n + r.faults, 0);
    expect(found / faults).toBeCloseTo(quality.recall[0], 3);
    expect(quality.towns).toBe(20);
  });
});
