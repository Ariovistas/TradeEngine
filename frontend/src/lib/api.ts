import type {
  AuditReport, EvidenceCheck, Explain, JournalBatch, MarketSnapshot, OpsOverview, Order, Portfolio,
  Receipt, Recovery, RunSummary, ScenarioProfile, Trade, Whoami,
} from './types';

/** An API error with the server's machine-readable code, if it sent one. */
export class ApiError extends Error {
  constructor(readonly status: number, readonly code: string | undefined, message: string,
              readonly retryable = false) {
    super(message);
  }
}

export type Fetch = typeof fetch;

/**
 * A thin, typed client. Tokens live only in memory: nothing is written to localStorage or cookies,
 * so closing the tab forgets them.
 */
export class Api {
  constructor(private readonly base = '/api/v1', private readonly fetchFn: Fetch = (...a) => fetch(...a)) {}

  private async call<T>(path: string, token?: string | null, init: RequestInit = {}): Promise<T> {
    const headers = new Headers(init.headers);
    if (token) headers.set('Authorization', 'Bearer ' + token);
    if (typeof init.body === 'string' && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
    const res = await this.fetchFn(this.base + path, { ...init, headers });
    const type = res.headers.get('Content-Type') ?? '';
    if (!res.ok) {
      const body = type.includes('json') ? await res.json().catch(() => ({})) : {};
      throw new ApiError(res.status, body.code, body.message ?? res.statusText ?? 'request failed',
        body.retryable === true || body.retryable === 'true');
    }
    if (type.includes('json')) return (await res.json()) as T;
    return (await res.blob()) as unknown as T;
  }

  health() { return this.call<{ status: string }>('/health'); }
  runs() { return this.call<RunSummary[]>('/runs'); }
  run(runId: string) { return this.call<RunSummary>(`/runs/${enc(runId)}`); }
  whoami(runId: string, token: string) { return this.call<Whoami>(`/runs/${enc(runId)}/whoami`, token); }
  market(runId: string, symbol: string) { return this.call<MarketSnapshot>(`/runs/${enc(runId)}/market/${enc(symbol)}`); }
  trades(runId: string) { return this.call<{ asOfSeq: string; trades: Trade[] }>(`/runs/${enc(runId)}/trades`); }
  explain(runId: string, tradeId: string) { return this.call<Explain>(`/runs/${enc(runId)}/trades/${enc(tradeId)}/explain`); }
  portfolio(runId: string, accountId: string, token: string) {
    return this.call<Portfolio>(`/runs/${enc(runId)}/accounts/${enc(accountId)}/portfolio`, token);
  }
  orders(runId: string, accountId: string, token: string) {
    return this.call<{ asOfSeq: string; orders: Order[] }>(`/runs/${enc(runId)}/accounts/${enc(accountId)}/orders`, token);
  }
  submit(runId: string, token: string, key: string, order: NewOrder) {
    return this.call<Receipt>(`/runs/${enc(runId)}/orders`, token,
      { method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify(order) });
  }
  cancel(runId: string, token: string, key: string, orderId: string) {
    return this.call<Receipt>(`/runs/${enc(runId)}/orders/${enc(orderId)}/cancel`, token,
      { method: 'POST', headers: { 'Idempotency-Key': key } });
  }
  profiles() { return this.call<ScenarioProfile[]>('/scenario-profiles'); }

  // ---------------------------------------------------------------- operator only
  createRun(admin: string, fixture: 'demo' | 'lab', runId: string) {
    return this.call<{ runId: string; participantTokens: Record<string, string> }>('/runs', admin,
      { method: 'POST', body: JSON.stringify({ fixture, runId }) });
  }
  lifecycle(admin: string, runId: string, action: 'ACTIVATE' | 'PAUSE' | 'RESUME' | 'CLOSE', key: string) {
    return this.call<Receipt>(`/runs/${enc(runId)}/lifecycle`, admin,
      { method: 'POST', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ action }) });
  }
  scenario(admin: string, runId: string, profile: string, seed: string, commands: string) {
    return this.call<Record<string, string>>(`/runs/${enc(runId)}/scenarios`, admin,
      { method: 'POST', body: JSON.stringify({ profile, seed, commands }) });
  }
  audit(admin: string, runId: string) { return this.call<AuditReport>(`/runs/${enc(runId)}/audit`, admin); }
  journal(admin: string, runId: string, afterSeq: number, limit = 50) {
    return this.call<{ runId: string; afterSeq: string; nextAfterSeq: string; batches: JournalBatch[] }>(
      `/runs/${enc(runId)}/journal?afterSeq=${afterSeq}&limit=${limit}`, admin);
  }
  overview(admin: string) { return this.call<OpsOverview>('/ops/overview', admin); }
  snapshot(admin: string, runId: string) {
    return this.call<{ seq: string; sha256: string; bytes: string }>(`/runs/${enc(runId)}/snapshots`, admin, { method: 'POST' });
  }
  recover(admin: string, runId: string) { return this.call<Recovery>(`/runs/${enc(runId)}/recover`, admin, { method: 'POST' }); }
  relay(admin: string, action: 'pause' | 'resume' | 'drain') {
    return this.call<Record<string, unknown>>(`/ops/relay/${action}`, admin, { method: 'POST' });
  }
  evidence(admin: string, runId: string) { return this.call<Blob>(`/runs/${enc(runId)}/evidence`, admin); }
  verifyEvidence(admin: string, zip: Blob) {
    return this.call<EvidenceCheck>('/evidence/verify', admin,
      { method: 'POST', headers: { 'Content-Type': 'application/zip' }, body: zip });
  }
}

export interface NewOrder {
  accountId: string;
  symbol: string;
  side: 'BUY' | 'SELL';
  limitTicks: string;
  lots: string;
  tif: 'GTC' | 'IOC';
}

function enc(s: string) { return encodeURIComponent(s); }

/** A fresh idempotency key. A retry of the same submission must reuse the key, not call this again. */
export function newKey(prefix = 'ui'): string {
  const bytes = new Uint8Array(12);
  crypto.getRandomValues(bytes);
  return prefix + '-' + Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}
