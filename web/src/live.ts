import { App } from './app';
import { h } from './dom';
import { frameOf } from './panel';
import { snapshotGate } from './sync';
import { t } from './i18n';
import type { Alarm, CityData, Day, Frame, PipelineSample, Series } from './model';

const STEP = 900_000;
const KEPT = 96;

interface Stats { messagesPerSecond: number; inBroker: number; p50Millis: number; p99Millis: number; sim: { buffered: number; simMillis: number; speed: number; credit: boolean } | null }

async function get<T>(path: string): Promise<T> {
  const response = await fetch(path);
  if (!response.ok) throw new Error(`${response.status} ${path}`);
  return response.json() as Promise<T>;
}

/** The same views over the running server: history first, then whatever the stream sends. */
export async function live(root: HTMLElement): Promise<void> {
  const [city, frames, alarms] = await Promise.all([get<CityData>('api/city'), get<Frame[]>('api/frames'), get<Alarm[]>('api/alarms')]);
  const day: Day = { recorded: '', city, start: frames[0]?.time ?? 0, step: STEP, frames: frames.slice(-KEPT), alarms, faults: [], series: {}, score: [], pipeline: [], books: null };

  const readings = async (device: number): Promise<Series> => {
    const from = day.frames[0]?.time ?? 0;
    const points = await get<{ time: number; rate: number; battery: number }[]>(`api/devices/${device}/readings?from=${from}&to=${from + day.frames.length * STEP}`);
    const series = { rate: new Array<number | null>(day.frames.length).fill(null), battery: new Array<number | null>(day.frames.length).fill(null) };
    for (const p of points) {
      const i = Math.floor((p.time - from) / STEP);
      if (i >= 0 && i < day.frames.length) {
        series.rate[i] = p.rate;
        series.battery[i] = p.battery;
      }
    }
    return series;
  };
  const control = (body: { speed?: number; credit?: boolean }) =>
    void fetch('api/control', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

  let app: App | null = null;
  const waiting = h('p', { class: 'waiting', role: 'status' }, t.waiting);
  const start = () => {
    if (app || !day.frames.length) return;
    app = new App(root, day, { readings, live: { control } });
  };
  root.replaceChildren(waiting);
  start();

  const stream = new EventSource('api/stream');
  // What was shown before stays selected while the day moves underneath it; only the latest frame follows.
  const merge = (arrived: Frame[]) => {
    const atEnd = !app || app.index >= day.frames.length - 1;
    const shown = app?.shownMillis ?? 0;
    const byTime = new Map([...day.frames, ...arrived].map((f) => [f.time, f]));
    day.frames = [...byTime.values()].sort((a, b) => a.time - b.time).slice(-KEPT);
    day.start = day.frames[0]?.time ?? 0;
    start();
    app?.refresh();
    app?.seek(atEnd ? day.frames.length - 1 : frameOf(day, shown + STEP));
  };
  const replaceAlarms = (current: Alarm[]) => {
    day.alarms = current;
    app?.refresh();
    app?.render();
  };
  // The stream only says what is new. Whatever was sent while there was no connection is asked for again.
  const gate = snapshotGate();
  stream.addEventListener('open', () => {
    void gate.snapshot(() => Promise.all([get<Frame[]>('api/frames'), get<Alarm[]>('api/alarms')]), ([missed, current]) => {
      merge(missed);
      replaceAlarms(current);
    });
  });
  stream.addEventListener('frames', (event) => gate.event(() => merge(JSON.parse(event.data) as Frame[])));
  stream.addEventListener('alarms', (event) => gate.event(() => replaceAlarms(JSON.parse(event.data) as Alarm[])));
  stream.addEventListener('stats', (event) => {
    const s = JSON.parse(event.data) as Stats;
    if (s.sim) app?.setting(s.sim);
    if (!app) return;
    const sample: PipelineSample = { time: s.sim?.simMillis ?? 0, rate: s.messagesPerSecond, p50: s.p50Millis, p99: s.p99Millis, gateways: s.sim?.buffered ?? 0, broker: s.inBroker };
    app.now = sample;
    app.render();
  });
}
