import { describe, expect, it } from 'vitest';
import {
  applyDelta, cumulative, fromSnapshot, linePath, priceSeries, reservePreview, shortHash, sortedAsks, sortedBids,
  spread, TAPE_LIMIT,
} from '../lib/book';
import type { MarketDelta, MarketSnapshot, Trade } from '../lib/types';

const snap = (over: Partial<MarketSnapshot> = {}): MarketSnapshot => ({
  type: 'snapshot', runId: 'r1', symbol: 'SIM-A', seq: '10', status: 'ACTIVE',
  bids: [{ priceTicks: '99', lots: '5', orders: '1' }, { priceTicks: '98', lots: '3', orders: '2' }],
  asks: [{ priceTicks: '101', lots: '4', orders: '1' }],
  trades: [{ tradeId: 'T7.1', seq: '7', symbol: 'SIM-A', lots: '1', priceTicks: '100', aggressorSide: 'BUY' }],
  ...over,
});

const delta = (from: number, over: Partial<MarketDelta> = {}): MarketDelta => ({
  type: 'delta', runId: 'r1', symbol: 'SIM-A', fromSeq: String(from), toSeq: String(from), status: 'ACTIVE',
  bids: [], asks: [], trades: [], ...over,
});

describe('book state', () => {
  it('starts from a snapshot with the cursor at its seq', () => {
    const s = fromSnapshot(snap());
    expect(s.cursor).toBe(10);
    expect(sortedBids(s).map((l) => l.priceTicks)).toEqual(['99', '98']);
    expect(sortedAsks(s).map((l) => l.priceTicks)).toEqual(['101']);
  });

  it('applies the next delta, replacing and removing levels', () => {
    const s = fromSnapshot(snap());
    const r = applyDelta(s, delta(11, {
      bids: [{ priceTicks: '99', lots: '0', orders: '0' }, { priceTicks: '100', lots: '2', orders: '1' }],
      asks: [{ priceTicks: '101', lots: '1', orders: '1' }],
    }));
    expect(r.outcome).toBe('APPLIED');
    expect(r.state.cursor).toBe(11);
    expect(sortedBids(r.state).map((l) => l.priceTicks)).toEqual(['100', '98']);
    expect(sortedAsks(r.state)[0].lots).toBe('1');
    expect(sortedBids(s).length).toBe(2);
  });

  it('ignores duplicates and asks for a resync on a gap', () => {
    const s = fromSnapshot(snap());
    expect(applyDelta(s, delta(10)).outcome).toBe('DUPLICATE');
    expect(applyDelta(s, delta(3)).outcome).toBe('DUPLICATE');
    const gap = applyDelta(s, delta(12));
    expect(gap.outcome).toBe('RESYNC_NEEDED');
    expect(gap.state).toBe(s);
  });

  it('ignores deltas for another run or symbol and rejects a malformed seq', () => {
    const s = fromSnapshot(snap());
    expect(applyDelta(s, delta(11, { runId: 'other' })).outcome).toBe('IGNORED');
    expect(applyDelta(s, delta(11, { symbol: 'SIM-B' })).outcome).toBe('IGNORED');
    expect(applyDelta(s, delta(11, { fromSeq: 'x' })).outcome).toBe('RESYNC_NEEDED');
  });

  it('keeps the tape newest first and bounded', () => {
    let s = fromSnapshot(snap({ trades: [] , seq: '0' }));
    for (let i = 1; i <= TAPE_LIMIT + 20; i++) {
      const t: Trade = { tradeId: `T${i}.1`, seq: String(i), symbol: 'SIM-A', lots: '1', priceTicks: String(100 + (i % 3)), aggressorSide: 'SELL' };
      s = applyDelta(s, delta(i, { trades: [t] })).state;
    }
    expect(s.trades.length).toBe(TAPE_LIMIT);
    expect(s.trades[0].seq).toBe(String(TAPE_LIMIT + 20));
  });

  it('orders trades within one batch by trade number', () => {
    const s = fromSnapshot(snap({ trades: [
      { tradeId: 'T9.2', seq: '9', symbol: 'SIM-A', lots: '1', priceTicks: '1', aggressorSide: 'BUY' },
      { tradeId: 'T9.10', seq: '9', symbol: 'SIM-A', lots: '1', priceTicks: '1', aggressorSide: 'BUY' },
      { tradeId: 'T9.1', seq: '9', symbol: 'SIM-A', lots: '1', priceTicks: '1', aggressorSide: 'BUY' },
    ] }));
    expect(s.trades.map((t) => t.tradeId)).toEqual(['T9.10', 'T9.2', 'T9.1']);
  });
});

describe('derived views', () => {
  it('computes spread and mid', () => {
    const s = fromSnapshot(snap());
    expect(spread(sortedBids(s), sortedAsks(s))).toEqual({ bestBid: 99, bestAsk: 101, spread: 2, mid: 100 });
    expect(spread([], sortedAsks(s)).spread).toBeNull();
  });

  it('accumulates depth away from the touch', () => {
    expect(cumulative([{ priceTicks: '99', lots: '5', orders: '1' }, { priceTicks: '98', lots: '3', orders: '1' }]))
      .toEqual([{ price: 99, total: 5 }, { price: 98, total: 8 }]);
  });

  it('builds an oldest-first price series and an SVG path', () => {
    const series = priceSeries([
      { tradeId: 'b', seq: '5', symbol: 'S', lots: '1', priceTicks: '110', aggressorSide: 'BUY' },
      { tradeId: 'a', seq: '2', symbol: 'S', lots: '1', priceTicks: '100', aggressorSide: 'BUY' },
    ]);
    expect(series).toEqual([{ seq: 2, price: 100 }, { seq: 5, price: 110 }]);
    const d = linePath(series.map((p) => ({ x: p.seq, y: p.price })), 100, 50, 0);
    expect(d).toBe('M0.0,50.0 L100.0,0.0');
    expect(linePath([], 10, 10)).toBe('');
    expect(linePath([{ x: 1, y: 1 }], 10, 10, 0)).toBe('M5.0,5.0');
  });

  it('previews reservations exactly with BigInt', () => {
    expect(reservePreview('BUY', '105', '6', '1', '1').text).toContain('630 cash');
    expect(reservePreview('BUY', '999999999999', '1000', '10', '5').text).toContain('49999999999950000 cash');
    expect(reservePreview('SELL', '50', '3', '10', '5').text).toContain('30 shares');
    expect(reservePreview('BUY', '0', '1', '1', '1').ok).toBe(false);
    expect(reservePreview('BUY', '1.5', '1', '1', '1').ok).toBe(false);
    expect(reservePreview('BUY', '10', '-1', '1', '1').ok).toBe(false);
  });

  it('shortens hashes', () => {
    expect(shortHash('abcdef0123456789', 6)).toBe('abcdef…');
    expect(shortHash(null)).toBe('');
  });
});
