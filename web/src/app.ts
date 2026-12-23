import { CityView, colour } from './city';
import { h, reducedMotion, s, set } from './dom';
import { clock, date, fill, lang, number, t } from './i18n';
import { cityLoadKw, isOpen, levels, Town, type Alarm, type Day, type Overload, type PipelineSample, type Quality, type Series } from './model';
import { buildingView, frameOf, overview, stories, storyView, type PanelHost, type Story } from './panel';
import { books, overload, pipelineStrip, quality } from './sections';

const REPOSITORY = 'https://github.com/UmutKaradurmus/meter-grid';
const FRAMES_PER_SECOND = 4;

/** The experiment settings the running simulator reports. */
export interface Setting { speed: number; credit: boolean }

export interface Options {
  readings: (device: number) => Promise<Series>;
  /** Present in the demo: the measured extras that a running stack does not have. */
  recorded?: { overload: Overload[]; quality: Quality | null };
  live?: { control: (body: { speed?: number; credit?: boolean }) => void };
}

type View = { kind: 'overview' } | { kind: 'story'; story: Story } | { kind: 'building'; id: number };

export class App implements PanelHost {
  index = 0;
  truth = false;
  readonly town: Town;
  private district: number | null = null;
  private view: View = { kind: 'overview' };
  private timer = 0;
  private readonly settings: [HTMLElement, (s: Setting) => boolean][] = [];
  private found: Story[] = [];
  private panelKey = '';
  /** Set by the live source: the newest pipeline figures. */
  now: PipelineSample | null = null;

  private readonly map: CityView;
  private readonly canvas = h('canvas', { tabindex: 0, role: 'img', 'aria-label': t.cityLabel });
  private readonly labels = h('div', { class: 'labels' });
  private readonly time = h('p', { class: 'clock' }, '00:00');
  private readonly load = h('b', {}, '–');
  private readonly alarmCount = h('b', {}, '0');
  private readonly alarmWord = h('span', {}, t.openAlarms);
  private readonly playButton = h('button', { class: 'play', 'data-key': 'play', onclick: () => this.toggle() });
  private readonly range = h('input', { type: 'range', min: 0, max: 0, step: 1, value: 0, 'data-key': 'range', 'aria-label': t.timeline });
  private readonly curve = s('svg', { viewBox: '0 0 1000 64', preserveAspectRatio: 'none', 'aria-hidden': 'true' });
  private readonly head = h('div', { class: 'playhead' });
  private readonly hours = h('div', { class: 'hours', 'aria-hidden': 'true' });
  private readonly panel = h('aside', { class: 'panel', 'aria-live': 'polite' });
  private readonly picker = h('select', { class: 'picker', 'data-key': 'district', 'aria-label': t.district });
  private readonly strip = pipelineStrip();

  constructor(root: HTMLElement, public day: Day, private readonly options: Options) {
    this.town = new Town(day.city);
    root.replaceChildren(...this.layout());
    this.map = new CityView(this.canvas, this.town);
    this.map.onLayout = (positions) => this.placeLabels(positions);
    this.wire();
    this.refresh();
    // Open in the morning with the day running: the alarms then arrive one by one.
    this.seek(options.live ? this.day.frames.length - 1 : Math.round(this.day.frames.length * 0.22));
    if (!options.live && !reducedMotion()) this.start();
  }

  readings(device: number): Promise<Series> {
    return this.options.readings(device);
  }

  private layout(): HTMLElement[] {
    const other = lang === 'en' ? 'tr' : 'en';
    const header = h('header', { class: 'top' },
      h('h1', {}, mark(), t.product),
      h('p', { class: 'tagline' }, t.tagline),
      h('nav', { 'aria-label': t.language },
        h('a', { href: `?lang=${other}`, hreflang: other, lang: other }, other === 'tr' ? 'Türkçe' : 'English'),
        h('a', { href: REPOSITORY, target: '_blank', rel: 'noopener' }, t.source)));

    this.picker.append(h('option', { value: '' }, t.wholeTown), ...this.day.city.districts.map((d) => h('option', { value: d.id }, d.name)));
    const ramp = h('div', { class: 'ramp', 'aria-hidden': 'true' },
      h('span', {}, t.quiet),
      h('i', { style: `background:linear-gradient(90deg, ${[20, 80, 110, 140, 200].map((l) => colour(l)).join(', ')})` }),
      h('span', {}, `${t.heavy} · ${t.perMeter}`),
      h('i', { class: 'silent' }), h('span', {}, t.noSignal));

    const stage = h('section', { class: 'stage' },
      h('div', { class: 'readouts' }, this.time,
        h('p', { class: 'fact' }, this.load, h('span', {}, t.load)),
        h('p', { class: 'fact alarms' }, this.alarmCount, this.alarmWord),
        this.picker),
      h('div', { class: 'map' }, this.canvas, this.labels),
      ramp,
      h('div', { class: 'scrubber' }, this.playButton, h('div', { class: 'track' }, this.curve, this.head, this.range, this.hours)));

    const source = h('p', { class: 'stamp' }, this.options.live ? t.live : fill(t.recorded, { date: date(this.day.recorded) }), ' · ',
      h('a', { href: REPOSITORY, target: '_blank', rel: 'noopener' }, t.source));

    const pipeline = h('section', { class: 'band', id: 'pipeline' }, h('h2', {}, t.pipeline), this.strip.element, this.options.live ? this.experiment() : null);
    const extras: HTMLElement[] = [];
    const recorded = this.options.recorded;
    if (recorded) {
      if (recorded.overload.length) extras.push(overload(recorded.overload));
      if (this.day.score.length) extras.push(quality(this.day, recorded.quality));
      if (this.day.books) extras.push(books(this.day.books));
    }
    return [header, h('main', {}, stage, this.panel), pipeline, ...extras, h('footer', {}, source)];
  }

  private experiment(): HTMLElement {
    const control = this.options.live!.control;
    const button = (label: string, body: { speed?: number; credit?: boolean }, active: (s: Setting) => boolean) => {
      const element = h('button', { 'aria-pressed': false, onclick: () => control(body) }, label);
      this.settings.push([element, active]);
      return element;
    };
    return h('div', { class: 'experiment segmented', role: 'group', 'aria-label': t.experiment },
      button(t.speedCalm, { speed: 180 }, (s) => s.speed === 180),
      button(t.speedRush, { speed: 2000 }, (s) => s.speed === 2000),
      button(t.creditOn, { credit: true }, (s) => s.credit),
      button(t.creditOff, { credit: false }, (s) => !s.credit));
  }

  /** Marks the buttons that describe how the town is being played right now. */
  setting(current: Setting): void {
    for (const [button, active] of this.settings) button.setAttribute('aria-pressed', String(active(current)));
  }

  /** The start of the quarter being shown. */
  get shownMillis(): number {
    return this.day.frames[this.index]?.time ?? 0;
  }

  private wire(): void {
    this.range.addEventListener('input', () => {
      this.stop();
      this.seek(Number(this.range.value));
    });
    this.picker.addEventListener('change', () => this.openDistrict(this.picker.value === '' ? null : Number(this.picker.value)));
    this.panel.addEventListener('change', (event) => {
      if ((event.target as HTMLElement).dataset['key'] === 'truth') {
        this.truth = (event.target as HTMLInputElement).checked;
        this.render();
      }
    });
    const at = (event: MouseEvent) => {
      const box = this.canvas.getBoundingClientRect();
      return this.map.hit(event.clientX - box.left, event.clientY - box.top);
    };
    this.canvas.addEventListener('click', (event) => {
      const { building, district } = at(event);
      if (district === null) this.close();
      else if (this.district !== district) this.openDistrict(district);
      else if (building !== null) this.openBuilding(building);
    });
    this.canvas.addEventListener('pointermove', (event) => {
      this.canvas.style.cursor = at(event).district === null ? 'default' : 'pointer';
    });
    this.canvas.addEventListener('keydown', (event) => {
      const arrows: Record<string, [number, number]> = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] };
      const move = arrows[event.key];
      if (!move || this.district === null) return;
      event.preventDefault();
      const current = this.view.kind === 'building' ? this.view.id : this.district * 200;
      this.openBuilding(this.map.step(current, ...move));
    });
    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape') this.close();
    });
  }

  private placeLabels(positions: { x: number; y: number }[]): void {
    if (!this.labels.childElementCount) {
      this.labels.append(...this.day.city.districts.map((d) => h('button', { 'data-key': `district:${d.id}`, onclick: () => this.openDistrict(d.id) }, d.name)));
    }
    const { clientWidth, clientHeight } = this.canvas;
    positions.forEach(({ x, y }, i) => {
      const label = this.labels.children[i] as HTMLElement;
      label.style.transform = `translate(${x}px, ${y}px) translate(-50%, -100%)`;
      label.hidden = (this.district !== null && this.district !== i) || x < 0 || x > clientWidth || y < 0 || y > clientHeight;
    });
  }

  openDistrict(district: number | null): void {
    this.district = district;
    this.view = { kind: 'overview' };
    this.render();
  }

  openBuilding(building: number, moveTo?: number): void {
    this.stop();
    this.district = this.town.places[building]!.district;
    this.view = { kind: 'building', id: building };
    if (moveTo !== undefined) this.index = moveTo;
    this.render();
    this.revealPanel();
  }

  openStory(story: Story): void {
    this.stop();
    this.district = story.district;
    this.view = { kind: 'story', story };
    this.index = story.frame;
    this.render();
    this.revealPanel();
  }

  close(): void {
    if (this.view.kind === 'overview') this.district = null;
    this.view = { kind: 'overview' };
    this.render();
  }

  /** On a narrow screen the panel is below the map; bring the map and the panel's heading into view together. */
  private revealPanel(): void {
    this.panel.scrollTop = 0;
    if (matchMedia('(max-width: 900px)').matches) this.panel.scrollIntoView({ block: 'nearest', behavior: reducedMotion() ? 'auto' : 'smooth' });
  }

  private toggle(): void {
    if (this.timer) return this.stop();
    if (this.index >= this.day.frames.length - 1) this.index = 0;
    this.start();
  }

  private start(): void {
    this.timer = window.setInterval(() => {
      if (this.index >= this.day.frames.length - 1) return this.stop();
      this.seek(this.index + 1);
    }, 1000 / FRAMES_PER_SECOND);
    this.button();
  }

  private stop(): void {
    window.clearInterval(this.timer);
    this.timer = 0;
    this.button();
  }

  private button(): void {
    const playing = this.timer !== 0;
    this.playButton.setAttribute('aria-label', playing ? t.pause : t.play);
    this.playButton.replaceChildren(s('svg', { viewBox: '0 0 16 16', width: 16, height: 16, 'aria-hidden': 'true' },
      s('path', { d: playing ? 'M4 3h3v10H4zM9 3h3v10H9z' : 'M4 2.5l9 5.5-9 5.5z', fill: 'currentColor' })));
  }

  seek(index: number): void {
    this.index = Math.min(this.day.frames.length - 1, Math.max(0, index));
    this.render();
  }

  /** The data grew or changed (live); redraw everything derived from it. */
  refresh(): void {
    this.found = stories(this.day, this.town);
    this.panelKey = '';
    this.range.max = String(Math.max(0, this.day.frames.length - 1));
    this.drawCurve();
    this.button();
  }

  private drawCurve(): void {
    const frames = this.day.frames;
    const loads = frames.map(cityLoadKw);
    const max = Math.max(1, ...loads) * 1.1;
    const x = (i: number) => (i / Math.max(1, frames.length - 1)) * 1000;
    const points = loads.map((v, i) => `${x(i).toFixed(1)} ${(60 - (v / max) * 56).toFixed(1)}`).join('L');
    const ticks = this.day.alarms.filter((a) => a.type !== 'BATTERY' || a.openedMillis > (frames[0]?.time ?? 0)).map((alarm: Alarm) => {
      const major = alarm.type === 'THEFT' || alarm.type === 'LEAK' || alarm.type === 'GATEWAY';
      const i = frameOf(this.day, alarm.openedMillis);
      return s('line', { x1: x(i), x2: x(i), y1: major ? 0 : 52, y2: 64, class: `tick ${major ? 'major' : ''} ${alarm.type.toLowerCase()}` });
    });
    this.curve.replaceChildren(s('path', { d: `M0 64L${points}L1000 64Z`, class: 'area' }), s('path', { d: `M${points}`, class: 'line' }), ...ticks);
    this.hours.replaceChildren(...[0, 1, 2, 3].map((q) => h('span', { style: `left:${q * 25}%` }, clock(frames[Math.floor((q * frames.length) / 4)]?.time ?? 0))));
  }

  render(): void {
    const frame = this.day.frames[this.index];
    if (!frame) return;
    const { step } = this.day;
    const open = this.day.alarms.filter((a) => isOpen(a, frame.time, step));
    const hour = ((frame.time / 3_600_000) % 24 + 24) % 24;
    const missed = this.truth ? this.day.faults.filter((f) => !f.found && f.fromMillis <= frame.time && f.toMillis > frame.time) : [];
    this.map.show({
      levels: levels(frame),
      alarms: open,
      missed,
      falseAlarms: new Set(this.truth ? open.filter((a) => a.judgement === 'FALSE') : []),
      night: Math.min(1, Math.max(0, (Math.abs(hour - 13) - 5) / 3)),
      district: this.district,
      building: this.view.kind === 'building' ? this.view.id : null,
    });
    set(this.time, clock(frame.time + step));
    set(this.load, `${number(cityLoadKw(frame) / 1000, 1)} MW`);
    set(this.alarmCount, number(open.length));
    set(this.alarmWord, open.length === 1 ? t.oneAlarm : t.openAlarms);
    this.range.value = String(this.index);
    this.range.setAttribute('aria-valuetext', clock(frame.time + step));
    this.head.style.left = `${(this.index / Math.max(1, this.day.frames.length - 1)) * 100}%`;
    this.picker.value = this.district === null ? '' : String(this.district);
    this.renderPanel(open);
    this.renderPipeline(frame.time);
  }

  /** The panel is rebuilt only when what it shows changes, so that focus and open lists survive the running clock. */
  private renderPanel(open: Alarm[]): void {
    const view = this.view;
    const key = view.kind === 'overview' ? `o:${this.truth}:${open.map((a) => a.type + a.subject).join()}`
      : view.kind === 'story' ? `s:${view.story.kind}` : `b:${view.id}:${this.truth}`;
    if (key === this.panelKey) return;
    this.panelKey = key;
    const opened = [...this.panel.querySelectorAll<HTMLElement>('details[open]')].map((d) => d.dataset['type']);
    const focused = this.panel.contains(document.activeElement) ? (document.activeElement as HTMLElement).dataset['key'] : undefined;
    const nodes = view.kind === 'overview' ? overview(this, this.found) : view.kind === 'story' ? storyView(this, view.story) : buildingView(this, view.id);
    this.panel.replaceChildren(...nodes);
    for (const type of opened) this.panel.querySelector(`details[data-type="${type}"]`)?.setAttribute('open', '');
    if (focused) this.panel.querySelector<HTMLElement>(`[data-key="${focused}"]`)?.focus();
  }

  private renderPipeline(time: number): void {
    const sample = this.now ?? this.day.pipeline.filter((p) => p.time <= time + this.day.step).at(-1) ?? this.day.pipeline[0];
    this.strip.update(sample ? [number(sample.gateways), number(sample.broker), number(sample.rate), `${number(sample.p99)} ${t.ms}`] : [null, null, null, null]);
  }
}

/** A small isometric block: the product's mark. */
function mark(): SVGSVGElement {
  return s('svg', { viewBox: '0 0 24 24', width: 26, height: 26, 'aria-hidden': 'true' },
    s('path', { d: 'M12 2l9 5-9 5-9-5z', fill: '#e2ad3b' }),
    s('path', { d: 'M3 7l9 5v10l-9-5z', fill: '#4f7a5b' }),
    s('path', { d: 'M21 7l-9 5v10l9-5z', fill: '#38593f' }));
}

