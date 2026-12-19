import type { Level, MarketDelta, MarketSnapshot, Trade } from './types';

/**
 * Client-side copy of one symbol's book, kept in step with the server by the plan's market-data
 * rule: start from a snapshot at seq S, then apply deltas whose fromSeq is exactly cursor + 1.
 * A delta at or below the cursor is a duplicate and is ignored; anything past cursor + 1 is a gap
 * and the book must be resynced from a fresh snapshot. The UI never guesses across a gap.
 */
export interface BookState {
  runId: string;
  symbol: string;
  cursor: number;
  status: string;
  bids: Map<number, Level>;
  asks: Map<number, Level>;
  trades: Trade[];
  resyncs: number;
}

export type DeltaOutcome = 'APPLIED' | 'DUPLICATE' | 'RESYNC_NEEDED' | 'IGNORED';

export const TAPE_LIMIT = 200;

export function fromSnapshot(s: MarketSnapshot, resyncs = 0): BookState {
  const bids = new Map<number, Level>();
  const asks = new Map<number, Level>();
  for (const l of s.bids) bids.set(Number(l.priceTicks), l);
  for (const l of s.asks) asks.set(Number(l.priceTicks), l);
  return {
    runId: s.runId, symbol: s.symbol, cursor: Number(s.seq), status: s.status, bids, asks,
    trades: [...s.trades].sort(byNewest).slice(0, TAPE_LIMIT), resyncs,
  };
}

/** Applies one delta. Returns the outcome and, when applied, a new state (the input is not mutated). */
export function applyDelta(state: BookState, d: MarketDelta): { outcome: DeltaOutcome; state: BookState } {
  if (d.runId !== state.runId || d.symbol !== state.symbol) return { outcome: 'IGNORED', state };
  const from = Number(d.fromSeq);
  if (!Number.isSafeInteger(from)) return { outcome: 'RESYNC_NEEDED', state };
  if (from <= state.cursor) return { outcome: 'DUPLICATE', state };
  if (from !== state.cursor + 1) return { outcome: 'RESYNC_NEEDED', state };
  const bids = new Map(state.bids);
  const asks = new Map(state.asks);
  for (const l of d.bids) setLevel(bids, l);
  for (const l of d.asks) setLevel(asks, l);
  const trades = d.trades.length ? [...d.trades, ...state.trades].sort(byNewest).slice(0, TAPE_LIMIT) : state.trades;
  return {
    outcome: 'APPLIED',
    state: { ...state, cursor: Number(d.toSeq), status: d.status, bids, asks, trades },
  };
}

function setLevel(side: Map<number, Level>, l: Level) {
  const p = Number(l.priceTicks);
  if (l.lots === '0') side.delete(p);
  else side.set(p, l);
}

function byNewest(a: Trade, b: Trade) {
  const s = Number(b.seq) - Number(a.seq);
  return s !== 0 ? s : b.tradeId.localeCompare(a.tradeId, 'en', { numeric: true });
}

/** Bids best (highest) first, asks best (lowest) first. */
export function sortedBids(state: BookState): Level[] {
  return [...state.bids.values()].sort((a, b) => Number(b.priceTicks) - Number(a.priceTicks));
}
export function sortedAsks(state: BookState): Level[] {
  return [...state.asks.values()].sort((a, b) => Number(a.priceTicks) - Number(b.priceTicks));
}

export interface Spread { bestBid: number | null; bestAsk: number | null; spread: number | null; mid: number | null }

export function spread(bids: Level[], asks: Level[]): Spread {
  const bestBid = bids.length ? Number(bids[0].priceTicks) : null;
  const bestAsk = asks.length ? Number(asks[0].priceTicks) : null;
  return {
    bestBid, bestAsk,
    spread: bestBid !== null && bestAsk !== null ? bestAsk - bestBid : null,
    mid: bestBid !== null && bestAsk !== null ? (bestAsk + bestBid) / 2 : null,
  };
}

/** Cumulative lots walking away from the touch, for the depth chart. */
export function cumulative(levels: Level[]): { price: number; total: number }[] {
  let total = 0;
  return levels.map((l) => ({ price: Number(l.priceTicks), total: (total += Number(l.lots)) }));
}

/** Trades oldest first as (seq, price) points for the price chart. */
export function priceSeries(trades: Trade[]): { seq: number; price: number }[] {
  return [...trades].reverse().map((t) => ({ seq: Number(t.seq), price: Number(t.priceTicks) }));
}

/** An SVG polyline path through points scaled into a width x height box. */
export function linePath(points: { x: number; y: number }[], width: number, height: number, pad = 4): string {
  if (!points.length) return '';
  const xs = points.map((p) => p.x);
  const ys = points.map((p) => p.y);
  const [x0, x1] = [Math.min(...xs), Math.max(...xs)];
  const [y0, y1] = [Math.min(...ys), Math.max(...ys)];
  const sx = (x: number) => pad + (x1 === x0 ? (width - 2 * pad) / 2 : ((x - x0) / (x1 - x0)) * (width - 2 * pad));
  const sy = (y: number) => height - pad - (y1 === y0 ? (height - 2 * pad) / 2 : ((y - y0) / (y1 - y0)) * (height - 2 * pad));
  return points.map((p, i) => `${i ? 'L' : 'M'}${sx(p.x).toFixed(1)},${sy(p.y).toFixed(1)}`).join(' ');
}

/**
 * What a new order would reserve, computed with BigInt from the decimal strings so it matches the
 * server exactly: a buy reserves limit x lots x lotSize x tickValue in cash minor units, a sell
 * reserves lots x lotSize shares. The server still decides; this is only a preview.
 */
export function reservePreview(side: 'BUY' | 'SELL', limitTicks: string, lots: string, lotSize: string,
                               tickValueMinor: string): { ok: boolean; text: string } {
  if (!/^[1-9][0-9]{0,17}$/.test(limitTicks) || !/^[1-9][0-9]{0,17}$/.test(lots)) {
    return { ok: false, text: 'Limit and lots must be whole numbers above zero.' };
  }
  const units = BigInt(lots) * BigInt(lotSize);
  if (side === 'SELL') return { ok: true, text: `Reserves ${units} shares until the order fills or is cancelled.` };
  const cash = BigInt(limitTicks) * units * BigInt(tickValueMinor);
  return { ok: true, text: `Reserves ${cash} cash (minor units) until the order fills or is cancelled.` };
}

export function shortHash(h: string | null | undefined, n = 10): string {
  return h ? h.slice(0, n) + '…' : '';
}
