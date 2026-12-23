import { App } from './app';
import type { Day, Overload, Quality, Series } from './model';
import dayJson from './recordings/day.json';
import offJson from './recordings/overload-off.json';
import onJson from './recordings/overload-on.json';
import qualityJson from './recordings/quality.json';

export function demo(root: HTMLElement): void {
  const day = dayJson as unknown as Day;
  const recorded = { overload: [onJson, offJson] as unknown as Overload[], quality: qualityJson as unknown as Quality };
  const readings = (device: number): Promise<Series> => Promise.resolve(day.series[device] ?? { rate: [] });
  new App(root, day, { readings, recorded });
}
