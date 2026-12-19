import { applyDelta, fromSnapshot, type BookState } from './book';
import type { MarketDelta, MarketSnapshot } from './types';

export type FeedStatus = 'connecting' | 'live' | 'resyncing' | 'reconnecting' | 'closed' | 'unavailable';

export interface FeedEvents {
  onBook(state: BookState): void;
  onStatus(status: FeedStatus, detail?: string): void;
}

/** Minimal WebSocket surface, so tests can drive the feed without a server. */
export interface SocketLike {
  readyState: number;
  send(data: string): void;
  close(code?: number, reason?: string): void;
  onopen: ((ev: unknown) => void) | null;
  onmessage: ((ev: { data: unknown }) => void) | null;
  onclose: ((ev: { code: number; reason: string }) => void) | null;
  onerror: ((ev: unknown) => void) | null;
}

export type SocketFactory = (url: string) => SocketLike;

export function defaultUrl(runId: string, symbol: string, loc: Location = window.location): string {
  const scheme = loc.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${scheme}//${loc.host}/ws/market?runId=${encodeURIComponent(runId)}&symbol=${encodeURIComponent(symbol)}`;
}

/**
 * Live market data for one run and symbol over /ws/market. The server sends a snapshot first, then
 * one delta per committed batch. On a gap the feed asks for a fresh snapshot ("resync"). If the
 * socket drops it reconnects with capped backoff. Close codes 4004 (unknown run or symbol) and 4029
 * (server full) stop the retries.
 */
export class MarketFeed {
  private socket: SocketLike | null = null;
  private state: BookState | null = null;
  private resyncs = 0;
  private attempt = 0;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private stopped = false;

  constructor(runId: string, symbol: string, private readonly events: FeedEvents,
              private readonly factory: SocketFactory = (u) => new WebSocket(u) as unknown as SocketLike,
              private readonly url: string = defaultUrl(runId, symbol)) {}

  start(): void {
    this.stopped = false;
    this.connect();
  }

  stop(): void {
    this.stopped = true;
    if (this.timer) clearTimeout(this.timer);
    this.timer = null;
    const s = this.socket;
    this.socket = null;
    if (s) s.close(1000, 'bye');
    this.events.onStatus('closed');
  }

  current(): BookState | null { return this.state; }

  private connect(): void {
    this.events.onStatus(this.attempt ? 'reconnecting' : 'connecting');
    const s = this.factory(this.url);
    this.socket = s;
    s.onopen = () => { this.attempt = 0; };
    s.onmessage = (ev) => this.message(String(ev.data));
    s.onerror = () => { /* onclose follows */ };
    s.onclose = (ev) => {
      if (this.socket !== s) return;
      this.socket = null;
      if (this.stopped) return;
      if (ev.code === 4004 || ev.code === 4029) {
        this.events.onStatus('unavailable', ev.code === 4004 ? 'unknown run or symbol' : 'server is at its session limit');
        return;
      }
      this.attempt++;
      const delay = Math.min(10_000, 250 * 2 ** Math.min(this.attempt, 6));
      this.events.onStatus('reconnecting', `retrying in ${Math.round(delay / 100) / 10}s`);
      this.timer = setTimeout(() => this.connect(), delay);
    };
  }

  private message(raw: string): void {
    let m: MarketSnapshot | MarketDelta;
    try {
      m = JSON.parse(raw);
    } catch {
      return;
    }
    if (m.type === 'snapshot') {
      this.state = fromSnapshot(m, this.resyncs);
      this.events.onBook(this.state);
      this.events.onStatus('live');
      return;
    }
    if (m.type !== 'delta' || !this.state) return;
    const r = applyDelta(this.state, m);
    if (r.outcome === 'APPLIED') {
      this.state = r.state;
      this.events.onBook(this.state);
    } else if (r.outcome === 'RESYNC_NEEDED') {
      this.resyncs++;
      this.events.onStatus('resyncing', `gap after seq ${this.state.cursor}`);
      if (this.socket && this.socket.readyState === 1) this.socket.send('resync');
    }
  }
}
