import { describe, expect, it } from 'vitest';
import { snapshotGate } from '../src/sync';

const later = () => {
  let resolve!: (value: string) => void;
  const promise = new Promise<string>((r) => { resolve = r; });
  return { promise, resolve };
};

describe('a snapshot beside a stream', () => {
  it('cannot overwrite an event that arrived while it was on its way', async () => {
    const gate = snapshotGate();
    let shown = '';
    const fetched = later();
    const done = gate.snapshot(() => fetched.promise, (s) => { shown = s; });
    gate.event(() => { shown = 'corrected'; });
    fetched.resolve('older');
    await done;
    expect(shown).toBe('corrected');
  });

  it('ignores a snapshot that a later one has replaced, and passes events through afterwards', async () => {
    const gate = snapshotGate();
    const seen: string[] = [];
    const first = later();
    const second = later();
    const one = gate.snapshot(() => first.promise, (s) => seen.push(s));
    const two = gate.snapshot(() => second.promise, (s) => seen.push(s));
    second.resolve('new');
    await two;
    first.resolve('old');
    await one;
    gate.event(() => seen.push('event'));
    expect(seen).toEqual(['new', 'event']);
  });

  it('drops what an earlier connection held: the later snapshot already contains it', async () => {
    const gate = snapshotGate();
    let shown = '';
    const first = later();
    const second = later();
    const one = gate.snapshot(() => first.promise, (s) => { shown = s; });
    gate.event(() => { shown = 'corrected once'; });
    const two = gate.snapshot(() => second.promise, (s) => { shown = s; });
    second.resolve('corrected twice');
    await two;
    first.resolve('old');
    await one;
    expect(shown).toBe('corrected twice');
  });

  it('releases what it held when the request fails', async () => {
    const gate = snapshotGate();
    const seen: string[] = [];
    const done = gate.snapshot(() => Promise.reject(new Error('offline')), () => seen.push('snapshot'));
    gate.event(() => seen.push('event'));
    await expect(done).rejects.toThrow('offline');
    expect(seen).toEqual(['event']);
  });
});
