import { reducedMotion } from './dom';
import { COLOURS, GLYPHS } from './glyphs';
import { BUILDINGS_PER_DISTRICT, watts, type Alarm, type Anomaly, type Place, type Town } from './model';

/*
 * The town in isometric projection on one canvas. World coordinates are tiles: districts of 20 by 10 buildings, three
 * across and four down, with a street between them.
 */
const COLUMNS = 3;
const BLOCK_W = 20;
const BLOCK_H = 10;
const STREET = 3;
const paths = new Map<Anomaly, Path2D>();

export interface Scene {
  levels: Uint8Array;
  alarms: Alarm[];
  /** Faults nobody raised an alarm for; drawn only when ground truth is shown. */
  missed: { type: Anomaly; subject: number }[];
  falseAlarms: Set<Alarm>;
  night: number;
  district: number | null;
  building: number | null;
}

interface Camera { u: number; v: number; scale: number }

const origin = (district: number) => ({ u: (district % COLUMNS) * (BLOCK_W + STREET), v: Math.floor(district / COLUMNS) * (BLOCK_H + STREET) });

/** Consumption from quiet (mist) to heavy (amber); the stops are mean watts per meter on a square-root scale. */
const RAMP: [number, number[]][] = [[0, [214, 224, 221]], [0.3, [222, 224, 205]], [0.55, [240, 213, 143]], [0.78, [226, 173, 59]], [1, [166, 103, 18]]];

export function colour(level: number, shade = 1): string {
  const t = Math.min(1, Math.max(0, (Math.sqrt(watts(level) / 4000) - 0.17) / 0.48));
  let i = 1;
  while (i < RAMP.length - 1 && RAMP[i]![0] < t) i++;
  const [a, from] = RAMP[i - 1]!;
  const [b, to] = RAMP[i]!;
  const k = (t - a) / (b - a);
  const channel = (c: number) => Math.round((from[c]! + (to[c]! - from[c]!) * k) * shade);
  return `rgb(${channel(0)} ${channel(1)} ${channel(2)})`;
}

export class CityView {
  private camera: Camera = { u: 0, v: 0, scale: 1 };
  private target: Camera = this.camera;
  private scene: Scene | null = null;
  private frame = 0;
  private width = 0;
  private height = 0;
  private readonly context: CanvasRenderingContext2D;
  private readonly order: Place[];
  /** Screen positions of the district labels changed. */
  onLayout: (positions: { x: number; y: number }[]) => void = () => {};

  constructor(private readonly canvas: HTMLCanvasElement, private readonly town: Town) {
    this.context = canvas.getContext('2d')!;
    // Painter's order: farther tiles (smaller u + v) first.
    const depth = (p: Place) => origin(p.district).u + p.x + origin(p.district).v + p.y;
    this.order = [...town.places].sort((a, b) => depth(a) - depth(b));
    new ResizeObserver(() => this.resize()).observe(canvas);
  }

  show(scene: Scene): void {
    const moved = !this.scene || this.scene.district !== scene.district;
    this.scene = scene;
    if (moved) this.aim();
    this.schedule();
  }

  private resize(): void {
    const ratio = Math.min(2, window.devicePixelRatio || 1);
    this.width = this.canvas.clientWidth;
    this.height = this.canvas.clientHeight;
    this.canvas.width = Math.round(this.width * ratio);
    this.canvas.height = Math.round(this.height * ratio);
    this.context.setTransform(ratio, 0, 0, ratio, 0, 0);
    this.aim(true);
    this.schedule();
  }

  /** The districts that exist, as a box in projected units (tile width 1). */
  private bounds(district: number | null) {
    const ids = district === null ? this.town.data.districts.map((d) => d.id) : [district];
    let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
    for (const id of ids) {
      const { u, v } = origin(id);
      for (const [cu, cv] of [[u, v], [u + BLOCK_W, v], [u, v + BLOCK_H], [u + BLOCK_W, v + BLOCK_H]] as const) {
        left = Math.min(left, (cu - cv) / 2);
        right = Math.max(right, (cu - cv) / 2);
        top = Math.min(top, (cu + cv) / 4);
        bottom = Math.max(bottom, (cu + cv) / 4);
      }
    }
    return { left: left - 0.6, right: right + 0.6, top: top - (district === null ? 1.6 : 2.4), bottom: bottom + 0.6 };
  }

  private aim(instantly = false): void {
    if (!this.width) return;
    const b = this.bounds(this.scene?.district ?? null);
    const scale = Math.min(this.width / (b.right - b.left), this.height / (b.bottom - b.top));
    this.target = { u: (b.left + b.right) / 2, v: (b.top + b.bottom) / 2, scale };
    if (instantly || reducedMotion() || this.camera.scale === 1) this.camera = this.target;
  }

  private schedule(): void {
    if (!this.frame) this.frame = requestAnimationFrame(() => this.tick());
  }

  private tick(): void {
    this.frame = 0;
    const { camera: c, target: t } = this;
    const moving = Math.abs(c.scale - t.scale) > 0.05 || Math.abs(c.u - t.u) > 0.01 || Math.abs(c.v - t.v) > 0.01;
    this.camera = moving
      ? { u: c.u + (t.u - c.u) * 0.2, v: c.v + (t.v - c.v) * 0.2, scale: c.scale + (t.scale - c.scale) * 0.2 }
      : t;
    this.draw();
    if (moving) this.schedule();
  }

  private point(u: number, v: number, z = 0): [number, number] {
    const { camera } = this;
    return [((u - v) / 2 - camera.u) * camera.scale + this.width / 2, ((u + v) / 4 - camera.v - z) * camera.scale + this.height / 2];
  }

  private polygon(points: [number, number][]): void {
    const c = this.context;
    c.beginPath();
    points.forEach(([x, y], i) => (i ? c.lineTo(x, y) : c.moveTo(x, y)));
    c.closePath();
  }

  private slab(u: number, v: number, w: number, d: number): [number, number][] {
    return [this.point(u, v), this.point(u + w, v), this.point(u + w, v + d), this.point(u, v + d)];
  }

  private heightOf(place: Place): number {
    return place.type === 1 ? 0.22 + place.floors * 0.1 : place.type === 2 ? 0.16 + place.floors * 0.06 : 0.12 + place.floors * 0.07;
  }

  /** Footprint of a building in world tiles. */
  private foot(place: Place) {
    const o = origin(place.district);
    const inset = place.type === 0 ? 0.24 : place.type === 2 ? 0.12 : 0.16;
    return { u: o.u + place.x + inset, v: o.v + place.y + inset, side: 1 - 2 * inset };
  }

  private draw(): void {
    const scene = this.scene;
    if (!scene) return;
    const c = this.context;
    c.clearRect(0, 0, this.width, this.height);
    const theft = new Set(scene.alarms.filter((a) => a.type === 'THEFT').map((a) => a.subject));
    const leak = new Set(scene.alarms.filter((a) => a.type === 'LEAK').map((a) => a.subject));
    const night = scene.night;

    for (const district of this.town.data.districts) {
      const { u, v } = origin(district.id);
      this.polygon(this.slab(u - 0.6, v - 0.6, BLOCK_W + 1.2, BLOCK_H + 1.2));
      c.fillStyle = mix([233, 238, 236], [209, 217, 224], night);
      c.fill();
      if (leak.has(district.id)) this.outline(COLOURS.LEAK, [2, 4], 'rgb(60 127 177 / .13)');
      if (theft.has(district.id)) this.outline(COLOURS.THEFT, [8, 5], leak.has(district.id) ? null : 'rgb(199 80 46 / .09)');
    }

    const shade = 1 - night * 0.08;
    for (const place of this.order) {
      const level = scene.levels[place.id] ?? 0;
      const { u, v, side } = this.foot(place);
      const height = this.heightOf(place);
      const dim = scene.district !== null && place.district !== scene.district;
      c.globalAlpha = dim ? 0.3 : 1;
      const top: [number, number][] = [this.point(u, v, height), this.point(u + side, v, height), this.point(u + side, v + side, height), this.point(u, v + side, height)];
      // Nothing heard: an empty frame where a building should glow.
      const silent = level === 0;
      this.polygon([top[1]!, top[2]!, this.point(u + side, v + side), this.point(u + side, v)]);
      c.fillStyle = silent ? '#c4ccce' : colour(level, 0.72 * shade);
      c.fill();
      this.polygon([top[3]!, top[2]!, this.point(u + side, v + side), this.point(u, v + side)]);
      c.fillStyle = silent ? '#d4dbdc' : colour(level, 0.85 * shade);
      c.fill();
      this.polygon(top);
      c.fillStyle = silent ? '#f6f8f7' : colour(level, shade);
      c.fill();
      if (place.id === scene.building) {
        c.strokeStyle = '#20262b';
        c.lineWidth = 2;
        c.stroke();
      }
    }
    c.globalAlpha = 1;
    this.markers(scene);
    this.onLayout(this.town.data.districts.map((d) => {
      const { u, v } = origin(d.id);
      const [x, y] = this.point(u + 1, v - 0.4, 0.5);
      return { x, y };
    }));
  }

  private outline(stroke: string, dash: number[], fill: string | null): void {
    const c = this.context;
    if (fill) {
      c.fillStyle = fill;
      c.fill();
    }
    c.setLineDash(dash);
    c.strokeStyle = stroke;
    c.lineWidth = 2;
    c.stroke();
    c.setLineDash([]);
  }

  private markers(scene: Scene): void {
    const c = this.context;
    const near = scene.district !== null;
    const size = near ? Math.max(9, Math.min(13, this.camera.scale * 0.35)) : Math.max(4.5, Math.min(7.5, this.camera.scale * 0.55));
    const pins: { x: number; y: number; type: Anomaly; hollow: boolean; doubtful: boolean }[] = [];
    const add = (type: Anomaly, subject: number, hollow: boolean, doubtful: boolean) => {
      if (type === 'THEFT' || type === 'LEAK') {
        const { u, v } = origin(subject);
        const [x, y] = this.point(u + (type === 'THEFT' ? 8 : 12), v + 5, 1);
        pins.push({ x, y, type, hollow, doubtful });
      } else if (type === 'GATEWAY') {
        const o = origin(Math.floor(subject / 8));
        const u = o.u + (subject % 4) * 5;
        const v = o.v + Math.floor((subject % 8) / 4) * 5;
        this.polygon(this.slab(u, v, 5, 5));
        this.outline(hollow ? '#6b757c' : COLOURS.GATEWAY, [3, 3], null);
        const [x, y] = this.point(u + 2.5, v + 2.5, 1.1);
        pins.push({ x, y, type, hollow, doubtful });
      } else {
        const place = this.town.placeOfMeter(subject);
        if (!place) return;
        const { u, v, side } = this.foot(place);
        const [x, y] = this.point(u + side / 2, v + side / 2, this.heightOf(place) + (near ? 0.6 : 0.35));
        pins.push({ x, y, type, hollow, doubtful });
      }
    };
    for (const alarm of scene.alarms) add(alarm.type, alarm.subject, false, scene.falseAlarms.has(alarm));
    for (const fault of scene.missed) add(fault.type, fault.subject, true, false);

    for (const pin of pins) {
      const big = pin.type === 'THEFT' || pin.type === 'LEAK' || pin.type === 'GATEWAY';
      const r = big ? Math.max(size, 9) * 1.15 : size;
      c.beginPath();
      c.arc(pin.x, pin.y, r, 0, 2 * Math.PI);
      c.fillStyle = pin.hollow ? 'rgb(246 248 247 / .65)' : '#ffffff';
      c.fill();
      c.lineWidth = 1.5;
      c.strokeStyle = pin.hollow || pin.doubtful ? '#6b757c' : COLOURS[pin.type];
      c.setLineDash(pin.hollow || pin.doubtful ? [2.5, 2] : []);
      c.stroke();
      c.setLineDash([]);
      let path = paths.get(pin.type);
      if (!path) paths.set(pin.type, (path = new Path2D(GLYPHS[pin.type])));
      c.save();
      c.translate(pin.x - r * 0.7, pin.y - r * 0.7);
      c.scale((r * 1.4) / 16, (r * 1.4) / 16);
      c.fillStyle = pin.hollow || pin.doubtful ? '#6b757c' : COLOURS[pin.type];
      c.fill(path, 'evenodd');
      c.restore();
    }
  }

  /** What is under a point of the canvas: the nearest building, else the district, else nothing. */
  hit(x: number, y: number): { building: number | null; district: number | null } {
    const inside = (points: [number, number][]) => {
      this.polygon(points);
      const ratio = this.canvas.width / this.width;
      return this.context.isPointInPath(x * ratio, y * ratio);
    };
    for (let i = this.order.length - 1; i >= 0; i--) {
      const place = this.order[i]!;
      const { u, v, side } = this.foot(place);
      const h = this.heightOf(place);
      const outline: [number, number][] = [this.point(u, v, h), this.point(u + side, v, h), this.point(u + side, v), this.point(u + side, v + side), this.point(u, v + side), this.point(u, v + side, h)];
      if (inside(outline)) return { building: place.id, district: place.district };
    }
    const district = this.town.data.districts.find((d) => {
      const { u, v } = origin(d.id);
      return inside(this.slab(u - 0.6, v - 0.6, BLOCK_W + 1.2, BLOCK_H + 1.2));
    });
    return { building: null, district: district?.id ?? null };
  }

  /** The building next to this one, for the arrow keys. */
  step(building: number, dx: number, dy: number): number {
    const place = this.town.places[building]!;
    const x = Math.min(BLOCK_W - 1, Math.max(0, place.x + dx));
    const y = Math.min(BLOCK_H - 1, Math.max(0, place.y + dy));
    return place.district * BUILDINGS_PER_DISTRICT + y * BLOCK_W + x;
  }
}

function mix(day: number[], night: number[], t: number): string {
  const channel = (i: number) => Math.round(day[i]! + (night[i]! - day[i]!) * t);
  return `rgb(${channel(0)} ${channel(1)} ${channel(2)})`;
}
