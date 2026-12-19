import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { BookState } from '../lib/book';
import { defaultUrl, MarketFeed, type FeedStatus } from '../lib/feed';
import { FakeSocket } from './fakes';

const snapshot = (seq: number) => ({
  type: 'snapshot', runId: 'r1', symbol: 'SIM-A', seq: String(seq), status: 'ACTIVE',
  bids: [{ priceTicks: '99', lots: '5', orders: '1' }], asks: [], trades: [],
});
const delta = (seq: number, lots = '1') => ({
  type: 'delta', runId: 'r1', symbol: 'SIM-A', fromSeq: String(seq), toSeq: String(seq), status: 'ACTIVE',
  bids: [{ priceTicks: '99', lots, orders: '1' }], asks: [], trades: [],
});

function make() {
  const books: BookState[] = [];
  const statuses: [FeedStatus, string | undefined][] = [];
  const feed = new MarketFeed('r1', 'SIM-A', {
    onBook: (b) => books.push(b),
    onStatus: (s, d) => statuses.push([s, d]),
  }, (u) => new FakeSocket(u), 'ws://test/ws/market');
  return { feed, books, statuses };
}

describe('MarketFeed', () => {
  beforeEach(() => { FakeSocket.all = []; vi.useFakeTimers(); });
  afterEach(() => vi.useRealTimers());

  it('goes live on the snapshot and applies contiguous deltas', () => {
    const { feed, books, statuses } = make();
    feed.start();
    const s = FakeSocket.all[0];
    s.open();
    s.push(snapshot(5));
    s.push(delta(6, '7'));
    s.push(delta(7, '0'));
    expect(statuses.map((x) => x[0])).toEqual(['connecting', 'live']);
    expect(books.at(-1)!.cursor).toBe(7);
    expect(books.at(-1)!.bids.size).toBe(0);
    expect(feed.current()!.cursor).toBe(7);
  });

  it('asks the server for a fresh snapshot on a gap and recovers', () => {
    const { feed, books, statuses } = make();
    feed.start();
    const s = FakeSocket.all[0];
    s.open();
    s.push(snapshot(5));
    s.push(delta(8));
    expect(s.sent).toEqual(['resync']);
    expect(statuses.at(-1)).toEqual(['resyncing', 'gap after seq 5']);
    s.push(snapshot(8));
    expect(books.at(-1)!.cursor).toBe(8);
    expect(books.at(-1)!.resyncs).toBe(1);
    expect(statuses.at(-1)![0]).toBe('live');
  });

  it('drops duplicates and garbage quietly', () => {
    const { feed, books } = make();
    feed.start();
    const s = FakeSocket.all[0];
    s.open();
    s.onmessage?.({ data: 'not json' });
    s.push(delta(1));
    expect(books.length).toBe(0);
    s.push(snapshot(5));
    s.push(delta(5));
    expect(books.length).toBe(1);
  });

  it('reconnects with backoff after a drop', () => {
    const { feed, statuses } = make();
    feed.start();
    FakeSocket.all[0].open();
    FakeSocket.all[0].serverClose(1006);
    expect(statuses.at(-1)![0]).toBe('reconnecting');
    vi.advanceTimersByTime(499);
    expect(FakeSocket.all.length).toBe(1);
    vi.advanceTimersByTime(1);
    expect(FakeSocket.all.length).toBe(2);
  });

  it('stops retrying on unknown run (4004) or a full server (4029)', () => {
    for (const code of [4004, 4029]) {
      FakeSocket.all = [];
      const { feed, statuses } = make();
      feed.start();
      FakeSocket.all[0].serverClose(code);
      expect(statuses.at(-1)![0]).toBe('unavailable');
      vi.advanceTimersByTime(60_000);
      expect(FakeSocket.all.length).toBe(1);
    }
  });

  it('closes cleanly on stop and ignores late events from the old socket', () => {
    const { feed, books, statuses } = make();
    feed.start();
    const s = FakeSocket.all[0];
    feed.stop();
    expect(s.closedWith).toBe(1000);
    s.serverClose(1006);
    vi.advanceTimersByTime(60_000);
    expect(FakeSocket.all.length).toBe(1);
    expect(statuses.at(-1)![0]).toBe('closed');
    expect(books.length).toBe(0);
  });

  it('builds ws and wss urls from the page location', () => {
    expect(defaultUrl('r 1', 'SIM-A', { protocol: 'http:', host: 'localhost:8074' } as Location))
      .toBe('ws://localhost:8074/ws/market?runId=r%201&symbol=SIM-A');
    expect(defaultUrl('r', 'S', { protocol: 'https:', host: 'x.test' } as Location)).toMatch(/^wss:/);
  });
});
