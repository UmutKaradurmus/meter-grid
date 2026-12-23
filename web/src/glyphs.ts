import { s } from './dom';
import type { Anomaly } from './model';

/** One shape per anomaly, in a 16 x 16 box, used on the map and in the lists, so that colour is never the only clue. */
export const GLYPHS: Record<Anomaly, string> = {
  STUCK: 'M3 5h10v2H3zM3 9h10v2H3z',
  SPIKE: 'M8 2l2.2 6H13v1.6H9.2L8 6.6 6.4 14 4.6 9.6H3V8h2.7l.8 2z',
  SWAPPED: 'M3 5h7V3l4 3-4 3V7H3zM13 11H6V9l-4 3 4 3v-2h7z',
  BATTERY: 'M6 2h4v1.5h2V14H4V3.5h2zM5.5 9v3.5h5V9z',
  GATEWAY: 'M7.2 7h1.6v7H7.2zM8 2.5a3 3 0 110 6 3 3 0 010-6zM2.4 1.6l12 12-1.1 1.1-12-12z',
  THEFT: 'M8 1.5l6.5 6.5L8 14.5 1.5 8zM7.1 4.5v5h1.8v-5zM7.1 10.3V12h1.8v-1.7z',
  LEAK: 'M8 1.5C8 1.5 3.5 7 3.5 10a4.5 4.5 0 009 0C12.5 7 8 1.5 8 1.5z',
};

export const COLOURS: Record<Anomaly, string> = {
  STUCK: '#c7502e', SPIKE: '#c7502e', SWAPPED: '#c7502e', BATTERY: '#c7502e', GATEWAY: '#20262b', THEFT: '#c7502e', LEAK: '#2f6890',
};

export const icon = (type: Anomaly, size = 16) =>
  s('svg', { viewBox: '0 0 16 16', width: size, height: size, 'aria-hidden': 'true' }, s('path', { d: GLYPHS[type], fill: COLOURS[type], 'fill-rule': 'evenodd' }));
