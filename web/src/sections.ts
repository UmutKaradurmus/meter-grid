import { chart } from './chart';
import { h, s } from './dom';
import { fill, locale, number, t } from './i18n';
import { ANOMALIES, type Books, type Day, type Overload, type Quality, type ScoreRow } from './model';

const PARENT = '#20262b';
const WATER = '#3c7fb1';

const section = (id: string, title: string, ...children: (Node | null)[]) =>
  h('section', { class: 'band', id, 'aria-labelledby': `${id}-title` }, h('h2', { id: `${id}-title` }, title), ...children.filter((c): c is Node => !!c));

/** The four places a reading passes, with a travelling dot between them; figures are filled in as time moves. */
export function pipelineStrip(): { element: HTMLElement; update: (values: (string | null)[]) => void } {
  const figures: HTMLElement[] = [];
  const stages = [t.stages.gateways, t.stages.broker, t.stages.server, t.stages.latency].map(([name, what]) => {
    const figure = h('b', {}, '–');
    figures.push(figure);
    return h('li', {}, h('span', { class: 'stage-name' }, name), figure, h('span', { class: 'stage-what' }, what));
  });
  return {
    element: h('ol', { class: 'pipeline', 'aria-label': t.pipeline }, ...stages),
    update: (values) => values.forEach((value, i) => (figures[i]!.textContent = value ?? '–')),
  };
}

export function overload(runs: Overload[]): HTMLElement {
  const body = h('div', { class: 'overload' });
  const buttons = runs.map((run, i) => h('button', { 'data-key': `credit:${run.credit ? 'on' : 'off'}`, 'aria-pressed': i === 0, onclick: () => show(i) }, run.credit ? t.creditOn : t.creditOff));

  const show = (chosen: number) => {
    buttons.forEach((b, i) => b.setAttribute('aria-pressed', String(i === chosen)));
    const run = runs[chosen]!;
    const samples = run.samples;
    const max = (pick: (s: Overload['samples'][number]) => number) => Math.max(...runs.flatMap((r) => r.samples.map(pick)));
    const seconds = (i: number) => `${samples[i]?.second ?? 0} s`;
    const ticks: [number, string][] = [0, 0.25, 0.5, 0.75].map((share) => Math.floor(share * samples.length)).map((i) => [i, seconds(i)]);
    const worst = Math.max(...samples.map((s) => s.p99));
    const stored = run.audited - run.missing;
    const facts: [string, string, string][] = [
      ['stored', number(stored), ''],
      ['unconfirmed', fill(t.ofLimit, { n: number(Math.max(...samples.map((s) => s.outstanding))), limit: number(run.limit) }), run.credit ? 'good' : 'bad'],
      ['delayed', `${number(worst / 1000, 1)} s`, ''],
      ['shed', number(run.readingsShed), run.readingsShed ? 'warn' : ''],
      ['dropped', number(run.brokerDropped), run.brokerDropped ? 'bad' : 'good'],
      ['missing', number(run.missing), run.missing ? 'bad' : 'good'],
      ['duplicated', number(run.duplicated), run.duplicated ? 'bad' : 'good'],
    ];
    // One scale for both runs, so that switching between them compares like with like.
    body.replaceChildren(
      h('div', { class: 'charts' },
        h('div', {}, h('h3', {}, t.perSecond), chart({ lines: [
          { name: t.offered, colour: PARENT, values: samples.map((s) => s.offered), dashed: true },
          { name: t.committed, colour: WATER, values: samples.map((s) => s.committed), area: true },
        ], unit: '', height: 150, ticks, at: seconds, label: t.perSecond, max: max((s) => Math.max(s.offered, s.committed)) })),
        h('div', {}, h('h3', {}, t.backlog), chart({ lines: [
          { name: t.atGateways, colour: PARENT, values: samples.map((s) => s.gateways), area: true },
          { name: t.inBroker, colour: WATER, values: samples.map((s) => s.broker), area: true },
        ], unit: '', height: 150, ticks, at: seconds, label: t.backlog, max: max((s) => Math.max(s.gateways, s.broker)) }))),
      h('dl', { class: 'facts' }, ...facts.map(([key, value, tone]) => h('div', { class: tone }, h('dt', {}, t.outcome[key as keyof typeof t.outcome]), h('dd', {}, value)))),
    );
  };
  show(0);
  return section('overload', t.overload,
    h('p', { class: 'lead' }, fill(t.overloadText, { seconds: runs[0]?.disturbedSeconds ?? 0 })),
    h('div', { class: 'segmented', role: 'group', 'aria-label': t.experiment }, ...buttons),
    body);
}

function meter(found: number, total: number): Node {
  const share = total ? found / total : 0;
  return s('svg', { viewBox: '0 0 100 8', preserveAspectRatio: 'none', class: 'meter-bar', 'aria-hidden': 'true' },
    s('rect', { width: 100, height: 8, rx: 2, class: 'track' }), s('rect', { width: 100 * share, height: 8, rx: 2, class: 'fill' }));
}

export function quality(day: Day, many: Quality | null): HTMLElement {
  const row = (rows: ScoreRow[], type: string) => rows.find((r) => r.type === type)!;
  const cell = (r: ScoreRow) => h('td', {}, h('span', { class: 'ratio' }, `${number(r.found)} / ${number(r.faults)}`), meter(r.found, r.faults));
  const delay = (r: ScoreRow) => (r.delayMinutes === null ? '–' : r.delayMinutes < 90 ? `${number(r.delayMinutes)} ${t.minutes}` : `${number(r.delayMinutes / 60, 1)} ${t.hours}`);
  const alarms = (r: ScoreRow) => h('td', { class: 'count' }, number(r.falseAlarms), r.wrongType ? h('small', {}, ` ${fill(t.wrongType, { n: number(r.wrongType) })}`) : null);

  const head = h('tr', {}, h('th', { scope: 'col' }, t.columns.fault), h('th', { scope: 'col' }, t.thisDay), h('th', { scope: 'col' }, t.columns.alarms),
    many ? h('th', { scope: 'col' }, fill(t.otherTowns, { towns: many.towns })) : null, many ? h('th', { scope: 'col' }, t.columns.alarms) : null,
    h('th', { scope: 'col' }, t.columns.delay));
  const body = ANOMALIES.map((type) => {
    const here = row(day.score, type);
    const there = many ? row(many.rows, type) : null;
    return h('tr', {}, h('th', { scope: 'row' }, t.anomaly[type]), cell(here), alarms(here),
      there ? cell(there) : null, there ? alarms(there) : null,
      h('td', { class: 'count' }, delay(there ?? here)));
  });

  const percent = (v: number) => v.toLocaleString(locale, { style: 'percent', maximumFractionDigits: 1 });
  const totals = many ? h('dl', { class: 'facts wide' },
    ...([['precision', many.precision], ['recall', many.recall]] as const).map(([key, [value, low, high]]) =>
      h('div', {}, h('dt', {}, t[key]), h('dd', {}, percent(value)), h('dd', { class: 'sub' }, fill(t.range, { low: percent(low), high: percent(high) }))))) : null;

  return section('quality', t.quality,
    h('p', { class: 'lead' }, fill(t.qualityText, { towns: many?.towns ?? 0 })),
    totals,
    h('div', { class: 'table-wrap' }, h('table', {}, h('thead', {}, head), h('tbody', {}, ...body))),
    h('h3', {}, t.confusions),
    h('ul', { class: 'confusions' }, ...t.confusionList.map((text) => h('li', {}, text))),
    h('p', { class: 'note' }, t.honest));
}

export function books(b: Books): HTMLElement {
  const line = (key: keyof typeof t.book, value: number, indent = false, tone = '') =>
    h('div', { class: `${indent ? 'indent' : ''} ${tone}` }, h('dt', {}, t.book[key]), h('dd', {}, number(value)));
  return section('books', t.books,
    h('p', { class: 'lead' }, t.booksText),
    h('div', { class: 'ledger' },
      h('dl', {}, line('produced', b.produced), line('radioLost', b.radioLost, true), line('shed', b.readingsShed, true),
        line('published', b.published), line('repeats', b.repeats, true), line('dropped', b.brokerDropped, true, b.brokerDropped ? 'bad' : 'good')),
      h('dl', {}, line('stored', b.ledger.stored), line('lateMerged', b.ledger.lateMerged, true), line('duplicate', b.ledger.duplicate),
        line('tooLate', b.ledger.tooLate), line('missing', b.missing, false, b.missing ? 'bad' : 'good'), line('twice', b.duplicated, false, b.duplicated ? 'bad' : 'good'))));
}
