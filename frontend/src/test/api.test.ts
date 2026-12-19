import { describe, expect, it, vi } from 'vitest';
import { Api, ApiError, newKey } from '../lib/api';
import { json } from './fakes';

describe('Api', () => {
  it('sends the bearer token, idempotency key and JSON body', async () => {
    const f = vi.fn(async () => json({ seq: '2', outcome: 'ACCEPTED', command: 'NewOrder', hash: 'h' }));
    const api = new Api('/api/v1', f as unknown as typeof fetch);
    await api.submit('run 1', 'tok', 'k1', { accountId: 'A', symbol: 'SIM-A', side: 'BUY', limitTicks: '1', lots: '1', tif: 'GTC' });
    const [url, init] = f.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe('/api/v1/runs/run%201/orders');
    const h = new Headers(init.headers);
    expect(h.get('Authorization')).toBe('Bearer tok');
    expect(h.get('Idempotency-Key')).toBe('k1');
    expect(h.get('Content-Type')).toBe('application/json');
    expect(JSON.parse(String(init.body)).side).toBe('BUY');
  });

  it('turns error bodies into ApiError with code and retryable', async () => {
    const api = new Api('/api/v1', (async () => json({ code: 'RATE_LIMITED', message: 'slow down', retryable: 'true' }, 429)) as unknown as typeof fetch);
    const err = await api.runs().catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(429);
    expect(err.code).toBe('RATE_LIMITED');
    expect(err.retryable).toBe(true);
  });

  it('handles a non-JSON error', async () => {
    const api = new Api('/api/v1', (async () => new Response('boom', { status: 502, statusText: 'Bad Gateway' })) as unknown as typeof fetch);
    const err = await api.health().catch((e) => e);
    expect(err.status).toBe(502);
    expect(err.code).toBeUndefined();
  });

  it('posts evidence as a zip and reads the verdict', async () => {
    const f = vi.fn(async () => json({ ok: true, runId: 'r', headSeq: '3', replayDigest: 'd', files: [], findings: [] }));
    const api = new Api('/api/v1', f as unknown as typeof fetch);
    const v = await api.verifyEvidence('admin', new Blob([new Uint8Array([80, 75])]));
    expect(v.ok).toBe(true);
    const init = (f.mock.calls[0] as unknown as [string, RequestInit])[1];
    expect(new Headers(init.headers).get('Content-Type')).toBe('application/zip');
  });

  it('makes distinct random keys', () => {
    const a = newKey('order');
    expect(a).toMatch(/^order-[0-9a-f]{24}$/);
    expect(newKey()).not.toBe(newKey());
  });
});
