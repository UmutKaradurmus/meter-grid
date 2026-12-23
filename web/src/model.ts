/** The shapes shared by the recordings and the live API, and the registry arithmetic both need. */

export type Anomaly = 'STUCK' | 'SPIKE' | 'SWAPPED' | 'BATTERY' | 'GATEWAY' | 'THEFT' | 'LEAK';
export const ANOMALIES: readonly Anomaly[] = ['THEFT', 'LEAK', 'GATEWAY', 'STUCK', 'SPIKE', 'SWAPPED', 'BATTERY'];
export type Judgement = 'CORRECT' | 'REPEAT' | 'WRONG_TYPE' | 'FALSE';

export interface District { id: number; name: string }
export interface CityData { districts: District[]; buildings: number[][]; meters: number; devices: number; gateways: number }
export interface Frame { time: number; buildings: string; districts: number[][] }
export interface Alarm {
  type: Anomaly;
  subject: number;
  openedMillis: number;
  closedMillis: number | null;
  value: number;
  expected: number;
  judgement?: Judgement;
}
export interface Fault { type: Anomaly; subject: number; fromMillis: number; toMillis: number; found: boolean }
export interface Series { rate: (number | null)[]; peers?: (number | null)[]; battery?: (number | null)[] }
export interface ScoreRow { type: Anomaly; faults: number; found: number; correct: number; wrongType: number; falseAlarms: number; delayMinutes: number | null }
export interface PipelineSample { time: number; rate: number; p50: number; p99: number; gateways: number; broker: number }
export interface Ledger { deliveries: number; stored: number; duplicate: number; lateMerged: number; tooLate: number; rejected: number }
export interface Books {
  produced: number; radioLost: number; shed: number; published: number; repeats: number; brokerDropped: number;
  readingsShed: number; ledger: Ledger; audited: number; missing: number; duplicated: number; unexpected: number;
}
export interface Day {
  recorded: string;
  city: CityData;
  start: number;
  step: number;
  frames: Frame[];
  alarms: Alarm[];
  faults: Fault[];
  series: Record<string, Series>;
  score: ScoreRow[];
  pipeline: PipelineSample[];
  books: Books | null;
}
export interface OverloadSample { second: number; offered: number; committed: number; gateways: number; broker: number; shed: number; dropped: number; p99: number; outstanding: number }
export interface Overload {
  recorded: string; credit: boolean; calmSeconds: number; disturbedSeconds: number; samples: OverloadSample[];
  produced: number; radioLost: number; shed: number; published: number; brokerDropped: number;
  audited: number; missing: number; duplicated: number;
  /** What the gateways together may have unconfirmed with the credit window on. */
  limit: number; readingsShed: number;
}
export interface Quality { seeds: string; towns: number; rows: ScoreRow[]; precision: [number, number, number]; recall: [number, number, number] }

/** Electric and water meters per building type, in the order of the server's enum: house, apartment block, shop. */
export const METERS: readonly (readonly [number, number])[] = [[1, 1], [45, 10], [5, 1]];
export const BUILDINGS_PER_DISTRICT = 200;
export const FULL_SCALE_WATTS = 4000;

export interface Place { id: number; district: number; x: number; y: number; type: number; floors: number; first: number; gateway: number }

export class Town {
  readonly places: Place[];
  private readonly buildingOf: Int32Array;

  constructor(readonly data: CityData) {
    let device = 0;
    this.buildingOf = new Int32Array(data.meters);
    this.places = data.buildings.map(([x = 0, y = 0, type = 0, floors = 1], id) => {
      const district = Math.floor(id / BUILDINGS_PER_DISTRICT);
      const place = { id, district, x, y, type, floors, first: device, gateway: district * 8 + Math.floor(y / 5) * 4 + Math.floor(x / 5) };
      const [electric, water] = METERS[type]!;
      this.buildingOf.fill(id, device, device + electric + water);
      device += electric + water;
      return place;
    });
  }

  placeOfMeter(device: number): Place | undefined {
    return device < this.data.meters ? this.places[this.buildingOf[device]!] : undefined;
  }

  isWater(device: number): boolean {
    const place = this.placeOfMeter(device);
    return !!place && device - place.first >= METERS[place.type]![0];
  }

  /** The district an alarm is in, whatever its subject. */
  districtOf(alarm: { type: Anomaly; subject: number }): number {
    if (alarm.type === 'THEFT' || alarm.type === 'LEAK') return alarm.subject;
    if (alarm.type === 'GATEWAY') return Math.floor(alarm.subject / 8);
    return this.placeOfMeter(alarm.subject)?.district ?? 0;
  }

  metersBehind(gateway: number): number {
    return this.places.filter((p) => p.gateway === gateway).reduce((n, p) => n + METERS[p.type]![0] + METERS[p.type]![1], 0);
  }
}

export function levels(frame: Frame): Uint8Array {
  const text = atob(frame.buildings);
  const bytes = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i++) bytes[i] = text.charCodeAt(i);
  return bytes;
}

/** Mean watts per reporting meter from a level byte; 0 means nothing was heard. */
export function watts(level: number): number {
  return level === 0 ? Number.NaN : FULL_SCALE_WATTS * ((level - 1) / 254) ** 2;
}

export const cityLoadKw = (frame: Frame): number => frame.districts.reduce((sum, d) => sum + (d[1] ?? 0), 0);

export const isOpen = (alarm: Alarm, time: number, step: number): boolean =>
  alarm.openedMillis <= time + step && (alarm.closedMillis === null || alarm.closedMillis > time + step);
