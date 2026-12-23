import { h, s } from './dom';
import { number } from './i18n';

export interface Line { name: string; values: (number | null)[]; colour: string; dashed?: boolean; area?: boolean }

export interface ChartOptions {
  lines: Line[];
  /** Text for the x position under the pointer. */
  at: (index: number) => string;
  unit: string;
  height?: number;
  ticks?: [number, string][];
  /** A vertical rule, for the moment an alarm was raised or the current time. */
  mark?: number;
  /** Shade between the first two lines where the first is above the second. */
  gap?: boolean;
  label: string;
  /** Top of the y axis, to give neighbouring charts one scale. */
  max?: number;
}

const WIDTH = 320;

/** A small line chart with a legend, a crosshair and the values under it. One y axis, always from zero or below. */
export function chart(o: ChartOptions): HTMLElement {
  const height = o.height ?? 120;
  const length = Math.max(...o.lines.map((l) => l.values.length));
  const all = o.lines.flatMap((l) => l.values.filter((v): v is number => v !== null));
  const max = Math.max(1e-9, o.max ?? 0, ...all) * 1.08;
  const min = Math.min(0, ...all);
  const x = (i: number) => (i / Math.max(1, length - 1)) * WIDTH;
  const y = (v: number) => height - 2 - ((v - min) / (max - min)) * (height - 14);

  const path = (values: (number | null)[]) => {
    let d = '';
    values.forEach((v, i) => {
      if (v !== null) d += `${d && values[i - 1] !== null ? 'L' : 'M'}${x(i).toFixed(1)} ${y(v).toFixed(1)}`;
    });
    return d;
  };

  const svg = s('svg', { viewBox: `0 0 ${WIDTH} ${height}`, preserveAspectRatio: 'none', role: 'img', 'aria-label': o.label, class: 'plot', style: `height:${height}px` });
  for (const share of [0.5, 1]) {
    svg.append(s('line', { x1: 0, x2: WIDTH, y1: y((max / 1.08) * share), y2: y((max / 1.08) * share), class: 'grid' }));
  }
  svg.append(s('line', { x1: 0, x2: WIDTH, y1: y(0), y2: y(0), class: 'base' }));
  const [a, b] = o.lines;
  if (o.gap && a && b) {
    let d = '';
    a.values.forEach((v, i) => {
      const w = b.values[i];
      const next = a.values[i + 1];
      const nextW = b.values[i + 1];
      if (v !== null && w !== null && w !== undefined && next != null && nextW != null && v > w) {
        d += `M${x(i)} ${y(v)}L${x(i + 1)} ${y(next)}L${x(i + 1)} ${y(Math.min(next, nextW))}L${x(i)} ${y(w)}Z`;
      }
    });
    svg.append(s('path', { d, class: 'gap' }));
  }
  for (const line of o.lines) {
    if (line.area) svg.append(s('path', { d: `${path(line.values)}L${WIDTH} ${y(0)}L0 ${y(0)}Z`, fill: line.colour, opacity: 0.16 }));
    svg.append(s('path', { d: path(line.values), fill: 'none', stroke: line.colour, 'stroke-width': 1.8, 'vector-effect': 'non-scaling-stroke', 'stroke-dasharray': line.dashed ? '4 3' : undefined }));
  }
  if (o.mark !== undefined) svg.append(s('line', { x1: x(o.mark), x2: x(o.mark), y1: 0, y2: height, class: 'mark' }));
  const cross = s('line', { x1: 0, x2: 0, y1: 0, y2: height, class: 'cross', visibility: 'hidden' });
  svg.append(cross);

  const readout = h('p', { class: 'readout' });
  const values = (i: number) => o.lines.map((l) => {
    const v = l.values[i];
    return `${l.name} ${v === null || v === undefined ? '–' : number(v, Math.abs(max) < 20 ? 1 : 0)}`;
  }).join(' · ');
  const rest = () => {
    readout.textContent = `${o.unit}`;
    cross.setAttribute('visibility', 'hidden');
  };
  rest();
  svg.addEventListener('pointermove', (event) => {
    const box = svg.getBoundingClientRect();
    const i = Math.round(Math.min(1, Math.max(0, (event.clientX - box.left) / box.width)) * (length - 1));
    cross.setAttribute('x1', String(x(i)));
    cross.setAttribute('x2', String(x(i)));
    cross.setAttribute('visibility', 'visible');
    readout.textContent = `${o.at(i)} · ${values(i)}`;
  });
  svg.addEventListener('pointerleave', rest);

  const axis = h('div', { class: 'axis', 'aria-hidden': 'true' });
  for (const [i, text] of o.ticks ?? []) axis.append(h('span', { style: `left:${(i / Math.max(1, length - 1)) * 100}%` }, text));
  const legend = h('p', { class: 'legend' }, ...o.lines.map((l) => h('span', {}, h('i', { style: `background:${l.colour}`, class: l.dashed ? 'dashed' : '' }), l.name)));
  return h('figure', { class: 'chart' }, o.lines.length > 1 ? legend : null, svg, axis, readout);
}
