import { chart, type Line } from './chart';
import { h } from './dom';
import { icon } from './glyphs';
import { clock, fill, number, t } from './i18n';
import { ANOMALIES, isOpen, levels, METERS, watts, type Alarm, type Anomaly, type Day, type Series, type Town } from './model';

/** What the side panel needs from the application. */
export interface PanelHost {
  day: Day;
  town: Town;
  index: number;
  truth: boolean;
  readings: (device: number) => Promise<Series>;
  openStory: (story: Story) => void;
  openBuilding: (building: number, moveTo?: number) => void;
  openDistrict: (district: number | null) => void;
  close: () => void;
}

export interface Story { kind: 'theft' | 'leak' | 'gateway'; alarm: Alarm; frame: number; district: number }

const DISTRICT = '#3c7fb1';
const PARENT = '#20262b';

/** The frame that covers a moment; before the first or after the last, that end. */
export const frameOf = (day: Day, millis: number): number => {
  const index = day.frames.findIndex((f) => f.time + day.step >= millis);
  return index < 0 ? Math.max(0, day.frames.length - 1) : index;
};

export const hourTicks = (day: Day): [number, string][] =>
  [0, 1, 2, 3].map((i) => Math.floor((i * day.frames.length) / 4)).map((i) => [i, clock(day.frames[i]?.time ?? 0)]);

/** The first trustworthy alarm of each district-scale kind; in a recording that means one that was right. */
export function stories(day: Day, town: Town): Story[] {
  const pick = (type: Anomaly, kind: Story['kind']): Story | null => {
    const found = day.alarms.filter((a) => a.type === type && (a.judgement ?? 'CORRECT') === 'CORRECT')
      // One that held is a clearer story than one that closed again.
      .sort((a, b) => Number(a.closedMillis !== null) - Number(b.closedMillis !== null) || a.openedMillis - b.openedMillis)[0];
    if (!found) return null;
    // A little after the alarm, when the picture has developed.
    const later = found.closedMillis ?? found.openedMillis + 12 * day.step;
    const frame = frameOf(day, Math.min(later - day.step, found.openedMillis + 6 * day.step));
    return { kind, alarm: found, frame, district: town.districtOf(found) };
  };
  return [pick('THEFT', 'theft'), pick('LEAK', 'leak'), pick('GATEWAY', 'gateway')].filter((s): s is Story => s !== null);
}

const districtName = (host: PanelHost, id: number): string => host.day.city.districts[id]?.name ?? '';

const back = (host: PanelHost) => h('button', { class: 'back', 'data-key': 'back', onclick: () => host.close() }, `← ${t.back}`);

export function storyText(host: PanelHost, story: Story): { title: string; text: string } {
  const s = t.stories[story.kind];
  const n = story.kind === 'gateway' ? number(host.town.metersBehind(story.alarm.subject)) : '';
  return { title: s.title, text: fill(s.text, { district: districtName(host, story.district), n }) };
}

export function storyView(host: PanelHost, story: Story): Node[] {
  const { day } = host;
  const s = t.stories[story.kind];
  const { title, text } = storyText(host, story);
  let lines: Line[];
  if (story.kind === 'gateway') {
    const behind = host.town.places.filter((p) => p.gateway === story.alarm.subject);
    lines = [{ name: s.a, colour: PARENT, area: true, values: day.frames.map((f) => {
      const bytes = levels(f);
      return behind.filter((p) => bytes[p.id] !== 0).length;
    }) }];
  } else {
    const parent = story.kind === 'theft' ? 0 : 2;
    lines = [
      { name: s.a, colour: PARENT, values: day.frames.map((f) => f.districts[story.district]?.[parent] ?? null) },
      { name: s.b, colour: DISTRICT, values: day.frames.map((f) => f.districts[story.district]?.[parent + 1] ?? null) },
    ];
  }
  return [
    back(host),
    h('h2', {}, title),
    h('p', { class: 'story-text' }, text),
    chart({ lines, unit: s.unit, height: 170, ticks: hourTicks(day), gap: lines.length > 1, mark: frameOf(day, story.alarm.openedMillis), at: (i) => clock(day.frames[i]?.time ?? 0), label: title }),
    h('p', { class: 'raised' }, icon(story.alarm.type), ` ${t.anomaly[story.alarm.type]} · ${fill(t.raisedAt, { time: clock(story.alarm.openedMillis) })}`),
  ];
}

export function overview(host: PanelHost, found: Story[]): Node[] {
  const { day, town } = host;
  const time = day.frames[host.index]?.time ?? 0;
  const open = day.alarms.filter((a) => isOpen(a, time, day.step));
  const cards = found.map((story, i) => h('button', { class: 'card', 'data-key': `story:${story.kind}`, onclick: () => host.openStory(story) },
    h('span', { class: 'ordinal' }, i + 1),
    h('span', { class: 'card-title' }, storyText(host, story).title),
    h('span', { class: 'card-meta' }, icon(story.alarm.type, 13), ` ${districtName(host, story.district)} · ${clock(story.alarm.openedMillis)}`)));

  const groups = ANOMALIES.map((type) => ({ type, alarms: open.filter((a) => a.type === type) })).filter((g) => g.alarms.length);
  const rows = groups.map(({ type, alarms }) => {
    const latest = [...alarms].sort((a, b) => b.openedMillis - a.openedMillis).slice(0, 8);
    return h('details', { class: 'group', 'data-type': type },
      h('summary', { 'data-key': `group:${type}` }, icon(type), h('span', {}, t.anomaly[type]), h('b', {}, number(alarms.length))),
      h('ul', {}, ...latest.map((alarm) => h('li', {}, alarmButton(host, alarm, town)))));
  });
  const nodes: (HTMLElement | null)[] = [
    cards.length ? h('h2', {}, t.discoveries) : null,
    ...cards,
    h('h2', {}, t.openNow),
    ...(rows.length ? rows : [h('p', { class: 'empty' }, t.none)]),
    day.faults.length ? h('label', { class: 'truth' }, h('input', { type: 'checkbox', 'data-key': 'truth', checked: host.truth }), h('span', {}, t.truth)) : null,
    host.truth ? h('p', { class: 'note' }, t.truthNote) : null,
  ];
  return nodes.filter((n) => n !== null);
}

function alarmButton(host: PanelHost, alarm: Alarm, town: Town): HTMLButtonElement {
  const district = town.districtOf(alarm);
  const place = town.placeOfMeter(alarm.subject);
  const meterAlarm = alarm.type !== 'THEFT' && alarm.type !== 'LEAK' && alarm.type !== 'GATEWAY';
  const what = meterAlarm ? fill(t.meter, { id: alarm.subject }) : districtName(host, district);
  return h('button', {
    class: 'alarm',
    onclick: () => (meterAlarm && place ? host.openBuilding(place.id) : host.openDistrict(district)),
  }, h('span', {}, what), h('span', { class: 'when' }, fill(t.raisedAt, { time: clock(alarm.openedMillis) })),
  host.truth && alarm.judgement === 'FALSE' ? h('em', {}, t.falseNote) : null);
}

export function buildingView(host: PanelHost, id: number): Node[] {
  const { day, town } = host;
  const place = town.places[id]!;
  const [electric, water] = METERS[place.type]!;
  const frames = day.frames.map(levels);
  const neighbours = town.places.filter((p) => p.district === place.district);
  const median = frames.map((bytes) => {
    const heard = neighbours.map((p) => bytes[p.id]!).filter((l) => l > 0).sort((a, b) => a - b);
    return heard.length ? watts(heard[Math.floor(heard.length / 2)]!) : null;
  });
  const own = frames.map((bytes) => (bytes[id] ? watts(bytes[id]!) : null));

  const mine = (device: number) => device >= place.first && device < place.first + electric + water;
  const meterTypes: Anomaly[] = ['STUCK', 'SPIKE', 'SWAPPED', 'BATTERY'];
  const alarms = day.alarms.filter((a) => meterTypes.includes(a.type) && mine(a.subject));
  const missed = host.truth ? day.faults.filter((f) => !f.found && meterTypes.includes(f.type) && mine(f.subject)) : [];
  const listed = [
    ...alarms.map((a) => ({ device: a.subject, type: a.type, note: fill(t.raisedAt, { time: clock(a.openedMillis) }) + (host.truth && a.judgement === 'FALSE' ? ` · ${t.falseNote}` : '') })),
    ...missed.map((f) => ({ device: f.subject, type: f.type, note: t.missedNote })),
  ].slice(0, 6);

  const meters = listed.map(({ device, type, note }) => {
    const box = h('div', { class: 'meter' },
      h('p', { class: 'raised' }, icon(type), ` ${t.anomaly[type]} · ${fill(t.meter, { id: device })} (${town.isWater(device) ? t.waterMeter : t.electricMeter})`),
      h('p', { class: 'note' }, note),
      h('p', { class: 'note loading' }, t.loading));
    void host.readings(device).then((series) => {
      const unit = town.isWater(device) ? 'l/h' : 'W';
      const lines: Line[] = [{ name: t.thisMeter, colour: '#c7502e', values: series.rate }];
      if (series.peers) lines.push({ name: t.peers, colour: DISTRICT, values: series.peers });
      const charts: HTMLElement[] = [chart({ lines, unit, height: 80, ticks: hourTicks(day), at: (i) => clock(day.frames[i]?.time ?? 0), label: t.anomaly[type] })];
      if (type === 'BATTERY' && series.battery) {
        charts.push(chart({ lines: [{ name: t.battery, colour: PARENT, values: series.battery.map((v) => (v === null ? null : v / 1000)) }], unit: 'V', height: 50, at: (i) => clock(day.frames[i]?.time ?? 0), label: t.battery }));
      }
      box.querySelector('.loading')?.replaceWith(...charts);
    });
    return box;
  });

  return [
    back(host),
    h('h2', {}, `${t.building[place.type]} · ${districtName(host, place.district)}`),
    h('p', { class: 'note' }, fill(t.meters, { e: electric, w: water })),
    chart({
      lines: [{ name: t.thisBuilding, colour: PARENT, values: own }, { name: t.neighbours, colour: DISTRICT, values: median, dashed: true }],
      unit: t.wattsPerMeter, height: 120, ticks: hourTicks(day), mark: host.index, at: (i) => clock(day.frames[i]?.time ?? 0), label: t.thisBuilding,
    }),
    ...(meters.length ? meters : [h('p', { class: 'empty' }, t.noAlarmsHere)]),
  ];
}
