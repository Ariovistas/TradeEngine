import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { Api } from '../lib/api';
import { OrderBook } from '../components/OrderBook';
import { DepthChart, PriceChart } from '../components/Charts';
import { TradeTape } from '../components/TradeTape';
import { Trader } from '../components/Trader';
import { Operator } from '../components/Operator';
import { FakeSocket, json } from './fakes';

const RUN = {
  runId: 'demo-01', status: 'ACTIVE', headSeq: '3', lastHash: 'h3', openOrders: '1', trades: '1',
  instruments: [{ symbol: 'SIM-A', lotSize: '1', maxLots: '1000', tickValueMinor: '1' }], accounts: '2', simulationOnly: true,
};
const TRADE = { tradeId: 'T3.1', seq: '3', symbol: 'SIM-A', lots: '4', priceTicks: '100', aggressorSide: 'BUY' };

type Handler = (url: string, init: RequestInit) => Response | Promise<Response>;

function fakeApi(routes: Record<string, Handler | unknown>) {
  const calls: { method: string; url: string; init: RequestInit }[] = [];
  const f = async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = String(input);
    const method = init.method ?? 'GET';
    calls.push({ method, url, init });
    for (const [pattern, r] of Object.entries(routes)) {
      const [m, p] = pattern.split(' ');
      const path = url.split('?')[0];
      const hit = p.endsWith('/') ? path.startsWith('/api/v1' + p) : path === '/api/v1' + p;
      if (m === method && hit) {
        return typeof r === 'function' ? (r as Handler)(url, init) : json(r);
      }
    }
    return json({ code: 'NOT_FOUND', message: 'no route ' + method + ' ' + url }, 404);
  };
  return { api: new Api('/api/v1', f as typeof fetch), calls };
}

describe('OrderBook and charts', () => {
  it('shows asks above bids with the spread between', () => {
    render(<OrderBook bids={[{ priceTicks: '99', lots: '5', orders: '1' }]} asks={[{ priceTicks: '102', lots: '2', orders: '1' }, { priceTicks: '101', lots: '1', orders: '1' }].sort((a, b) => +a.priceTicks - +b.priceTicks)} />);
    const rows = screen.getAllByRole('row').slice(1).map((r) => r.textContent);
    expect(rows[0]).toContain('102');
    expect(rows[1]).toContain('101');
    expect(rows[2]).toContain('Spread 2 ticks');
    expect(rows[3]).toContain('99');
  });

  it('says when a side is empty and lets a price be picked', async () => {
    const pick = vi.fn();
    render(<OrderBook bids={[{ priceTicks: '99', lots: '5', orders: '1' }]} asks={[]} onPick={pick} />);
    expect(screen.getByText('No asks')).toBeInTheDocument();
    expect(screen.getByText('One-sided book')).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: 'Use price 99' }));
    expect(pick).toHaveBeenCalledWith('99');
  });

  it('draws labelled charts and empty states', () => {
    const { rerender } = render(<DepthChart bids={[]} asks={[]} />);
    expect(screen.getByText(/No resting orders/)).toBeInTheDocument();
    rerender(<DepthChart bids={[{ priceTicks: '99', lots: '5', orders: '1' }]} asks={[{ priceTicks: '101', lots: '3', orders: '1' }]} />);
    expect(screen.getByRole('img', { name: /1 bid levels, 1 ask levels, deepest side 5 lots/ })).toBeInTheDocument();
    rerender(<PriceChart trades={[TRADE as never]} />);
    expect(screen.getByText(/after two trades/)).toBeInTheDocument();
    rerender(<PriceChart trades={[{ ...TRADE, tradeId: 'T5.1', seq: '5', priceTicks: '95' }, TRADE] as never} />);
    expect(screen.getByRole('img', { name: /2 trades from 100 to 95 ticks/ })).toBeInTheDocument();
  });
});

describe('TradeTape', () => {
  it('explains a trade from the server', async () => {
    const { api } = fakeApi({
      'GET /runs/demo-01/trades/T3.1/explain': {
        ...TRADE, maker: { orderId: 'o2', side: 'SELL', limitTicks: '100', acceptedSeq: '2' },
        taker: { orderId: 'o3', side: 'BUY', limitTicks: '105', acceptedSeq: '3' },
        priceImprovementTicks: '5', priceImprovementMinor: '20', rule: 'price-time priority',
        explanation: "Trades execute at the resting order's price, so the price is 100.",
      },
    });
    render(<TradeTape api={api} runId="demo-01" trades={[TRADE as never]} />);
    await userEvent.click(screen.getByRole('button', { name: 'Why this price?' }));
    const panel = await screen.findByRole('complementary', { name: /trade T3.1/ });
    expect(within(panel).getByText(/5 ticks \(20 minor units\)/)).toBeInTheDocument();
    await userEvent.click(within(panel).getByRole('button', { name: 'Close' }));
    expect(screen.queryByRole('complementary')).toBeNull();
  });
});

describe('Trader', () => {
  const base = {
    'GET /runs/demo-01/whoami': { runId: 'demo-01', role: 'participant', accountId: 'A' },
    'GET /runs/demo-01/accounts/A/portfolio': { accountId: 'A', asOfSeq: '3', cashAvailable: '390', cashReserved: '210', shares: { 'SIM-A': { available: '4', reserved: '0' } } },
    'GET /runs/demo-01/accounts/A/orders': { asOfSeq: '3', orders: [{ orderId: 'demo-01:3', accountId: 'A', symbol: 'SIM-A', side: 'BUY', limitTicks: '105', originalLots: '6', remainingLots: '2', filledLots: '4', terminatedLots: '0', tif: 'GTC', acceptanceSeq: '3', status: 'OPEN' }] },
  };
  const setup = (extra: Record<string, unknown>) => {
    const f = fakeApi({ ...base, ...extra });
    render(<Trader api={f.api} runId="demo-01" symbol="SIM-A" instrument={RUN.instruments[0]} cursor={3} price={null} />);
    return f;
  };
  const login = async () => {
    await userEvent.type(screen.getByLabelText('Participant token'), 'te_fake_participant');
    await userEvent.click(screen.getByRole('button', { name: 'Use token' }));
    await screen.findByText('Trading as account A.');
  };

  it('keeps the ticket locked until a participant token is accepted', async () => {
    setup({});
    expect(screen.getByRole('group', { name: /New SIM-A order/ })).toBeDisabled();
    await login();
    expect(screen.getByRole('group', { name: /New SIM-A order/ })).toBeEnabled();
    expect(await screen.findByText('390')).toBeInTheDocument();
    expect(screen.getByTitle('demo-01:3')).toHaveTextContent('3');
  });

  it('rejects a token for the wrong role', async () => {
    setup({ 'GET /runs/demo-01/whoami': { runId: 'demo-01', role: 'operator' } });
    await userEvent.type(screen.getByLabelText('Participant token'), 'x');
    await userEvent.click(screen.getByRole('button', { name: 'Use token' }));
    expect(await screen.findByText('That is not a participant token.')).toBeInTheDocument();
  });

  it('previews the reservation and submits with an idempotency key', async () => {
    const f = setup({ 'POST /runs/demo-01/orders': { seq: '4', outcome: 'ACCEPTED', command: 'NewOrder', hash: 'h', orderId: 'demo-01:4', filledLots: '0', fills: [], status: 'OPEN' } });
    await login();
    const limit = screen.getByLabelText('Limit (ticks)');
    await userEvent.clear(limit);
    await userEvent.type(limit, '105');
    const lots = screen.getByLabelText('Lots');
    await userEvent.clear(lots);
    await userEvent.type(lots, '6');
    expect(screen.getByText(/Reserves 630 cash/)).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: 'Submit buy' }));
    expect(await screen.findByText(/Seq 4: NewOrder accepted, order open/)).toBeInTheDocument();
    const post = f.calls.find((c) => c.method === 'POST')!;
    expect(new Headers(post.init.headers).get('Idempotency-Key')).toMatch(/^order-/);
    expect(JSON.parse(String(post.init.body))).toMatchObject({ accountId: 'A', side: 'BUY', limitTicks: '105', lots: '6', tif: 'GTC' });
  });

  it('shows a rejection reason from the engine', async () => {
    setup({ 'POST /runs/demo-01/orders': { seq: '5', outcome: 'REJECTED', command: 'NewOrder', hash: 'h', status: 'REJECTED', reason: 'INSUFFICIENT_CASH' } });
    await login();
    await userEvent.click(screen.getByRole('radio', { name: 'Sell' }));
    await userEvent.click(screen.getByRole('button', { name: 'Submit sell' }));
    expect(await screen.findByText(/rejected \(INSUFFICIENT_CASH\)/)).toBeInTheDocument();
  });

  it('retries a lost submission with the same key', async () => {
    let n = 0;
    const f = setup({
      'POST /runs/demo-01/orders': () => {
        n++;
        if (n === 1) throw new TypeError('network down');
        return json({ seq: '6', outcome: 'ACCEPTED', command: 'NewOrder', hash: 'h', status: 'OPEN' });
      },
    });
    await login();
    await userEvent.click(screen.getByRole('button', { name: 'Submit buy' }));
    await userEvent.click(await screen.findByRole('button', { name: 'Retry with the same key' }));
    expect(await screen.findByText(/Seq 6/)).toBeInTheDocument();
    const keys = f.calls.filter((c) => c.method === 'POST').map((c) => new Headers(c.init.headers).get('Idempotency-Key'));
    expect(keys.length).toBe(2);
    expect(keys[0]).toBe(keys[1]);
  });

  it('blocks a bad quantity before it reaches the server', async () => {
    setup({});
    await login();
    const lots = screen.getByLabelText('Lots');
    await userEvent.clear(lots);
    await userEvent.type(lots, '0');
    expect(screen.getByText(/whole numbers above zero/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Submit buy' })).toBeDisabled();
  });

  it('cancels an open order', async () => {
    const f = setup({ 'POST /runs/demo-01/orders/demo-01%3A3/cancel': { seq: '7', outcome: 'ACCEPTED', command: 'CancelOrder', hash: 'h', status: 'CANCELLED' } });
    await login();
    await userEvent.click(await screen.findByRole('button', { name: 'Cancel' }));
    expect(await screen.findByText(/Seq 7: CancelOrder accepted/)).toBeInTheDocument();
    expect(f.calls.some((c) => c.url.endsWith('/cancel'))).toBe(true);
  });
});

describe('Operator', () => {
  it('stays locked until an operator token is entered', async () => {
    const { api } = fakeApi({});
    render(<Operator api={api} runId="demo-01" onRunsChanged={() => {}} />);
    expect(screen.queryByRole('tablist')).toBeNull();
    await userEvent.type(screen.getByLabelText('Operator token'), 'dev-operator-token');
    await userEvent.click(screen.getByRole('button', { name: 'Unlock operator tools' }));
    expect(screen.getByRole('tablist')).toBeInTheDocument();
  });

  async function unlock(routes: Record<string, unknown>) {
    const f = fakeApi(routes);
    const changed = vi.fn();
    render(<Operator api={f.api} runId="demo-01" onRunsChanged={changed} />);
    await userEvent.type(screen.getByLabelText('Operator token'), 'dev-operator-token');
    await userEvent.click(screen.getByRole('button', { name: 'Unlock operator tools' }));
    return { ...f, changed };
  }

  it('creates and activates a run and shows its tokens once', async () => {
    const { calls, changed } = await unlock({
      'POST /runs/': { seq: '1', outcome: 'ACCEPTED', command: 'Lifecycle', hash: 'h' },
      'POST /runs': { runId: 'lab-x', participantTokens: { P01: 'te_fake_one', P02: 'te_fake_two' } },
    });
    await userEvent.type(screen.getByLabelText('Run id'), 'lab-x');
    await userEvent.click(screen.getByRole('button', { name: 'Create run' }));
    expect(await screen.findByText('te_fake_one')).toBeInTheDocument();
    expect(changed).toHaveBeenCalledWith('lab-x');
    expect(calls.map((c) => c.method + ' ' + c.url)).toEqual(['POST /api/v1/runs', 'POST /api/v1/runs/lab-x/lifecycle']);
  });

  it('runs an audit and shows the verdict and conservation table', async () => {
    await unlock({
      'GET /runs/demo-01/audit': { ok: true, runId: 'demo-01', headSeq: '3', lastHash: 'h', commands: '3', accepted: '3', rejected: '0', trades: '1', totals: { CASH: '1000' }, genesisTotals: { CASH: '1000' }, replayDigest: 'abc', liveDigest: 'abc', liveMatchesReplay: true, findings: [], checks: ['sequence and hash chain'], outboxPending: '0' },
    });
    await userEvent.click(screen.getByRole('tab', { name: 'Audit & evidence' }));
    await userEvent.click(screen.getByRole('button', { name: 'Run independent audit' }));
    expect(await screen.findByText('Audit passed')).toBeInTheDocument();
    expect(screen.getByText('✓ sequence and hash chain')).toBeInTheDocument();
  });

  it('shows a rejected evidence bundle', async () => {
    await unlock({ 'POST /evidence/verify': { ok: false, runId: null, headSeq: null, replayDigest: null, files: [], findings: ['manifest.json: checksum mismatch'] } });
    await userEvent.click(screen.getByRole('tab', { name: 'Audit & evidence' }));
    await userEvent.upload(screen.getByLabelText('Verify a bundle'), new File([new Uint8Array([1, 2])], 'x.zip', { type: 'application/zip' }));
    expect(await screen.findByText('Bundle rejected')).toBeInTheDocument();
    expect(screen.getByText('manifest.json: checksum mismatch')).toBeInTheDocument();
  });

  it('pages through the journal', async () => {
    const batch = (s: number) => ({ seq: String(s), hash: 'h' + s, prevHash: 'h' + (s - 1), outcome: s % 7 ? 'ACCEPTED' : 'REJECTED', command: { type: 'NewOrder', side: 'BUY', symbol: 'SIM-A', limitTicks: '100', lots: '1' }, events: ['OrderAccepted x'], deltas: '1' });
    await unlock({
      'GET /runs/demo-01/journal': (url: string) => {
        const after = Number(new URL(url, 'http://x').searchParams.get('afterSeq'));
        return json({ runId: 'demo-01', afterSeq: String(after), nextAfterSeq: String(after + 25), batches: Array.from({ length: after ? 5 : 25 }, (_, i) => batch(after + i + 1)) });
      },
    });
    await userEvent.click(screen.getByRole('tab', { name: 'Journal' }));
    expect(await screen.findByText('Batches 1 to 25')).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: 'Later' }));
    expect(await screen.findByText('Batches 26 to 30')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Later' })).toBeDisabled();
  });

  it('shows the operations overview and pauses the relay', async () => {
    let paused = false;
    const { calls } = await unlock({
      'GET /ops/overview': () => json({ simulationOnly: true, ready: true, runs: [{ runId: 'demo-01', status: 'ACTIVE', headSeq: '9', hold: null, outboxPending: '0', projectionSeq: '7', projectionLag: '2', projectionQuarantine: null, latestSnapshotSeq: '-1', lastRecovery: null }], relayPaused: paused, outboxPendingTotal: '2', wsSessions: '1', uptimeSeconds: '30', heapUsedMb: '40', recentAudit: [] }),
      'POST /ops/relay/pause': () => { paused = true; return json({ paused: true }); },
    });
    await userEvent.click(screen.getByRole('tab', { name: 'Operations' }));
    await userEvent.click(await screen.findByRole('button', { name: 'Pause relay' }));
    expect(await screen.findByText(/Relay paused/)).toBeInTheDocument();
    expect(await screen.findByRole('button', { name: 'Resume relay' })).toBeInTheDocument();
    expect(calls.some((c) => c.url.endsWith('/ops/relay/pause'))).toBe(true);
  });
});

describe('App', () => {
  beforeEach(() => { FakeSocket.all = []; });
  afterEach(() => vi.useRealTimers());

  it('shows the simulation badge, loads runs and renders live market data', async () => {
    const { api } = fakeApi({
      'GET /runs': [RUN],
      'GET /runs/demo-01/market/SIM-A': { type: 'snapshot', runId: 'demo-01', symbol: 'SIM-A', seq: '3', status: 'ACTIVE', bids: [], asks: [], trades: [], headSeq: '3', lagSeq: '0', stale: false },
    });
    render(<App api={api} socketFactory={(u) => new FakeSocket(u)} />);
    expect(screen.getByText('SIMULATION ONLY')).toBeInTheDocument();
    await waitFor(() => expect(FakeSocket.all.length).toBe(1));
    const s = FakeSocket.all[0];
    expect(s.url).toContain('runId=demo-01&symbol=SIM-A');
    act(() => {
      s.open();
      s.push({ type: 'snapshot', runId: 'demo-01', symbol: 'SIM-A', seq: '3', status: 'ACTIVE', bids: [{ priceTicks: '105', lots: '2', orders: '1' }], asks: [], trades: [TRADE] });
    });
    expect(await screen.findByText('Live · seq 3')).toBeInTheDocument();
    act(() => s.push({ type: 'delta', runId: 'demo-01', symbol: 'SIM-A', fromSeq: '4', toSeq: '4', status: 'ACTIVE', bids: [], asks: [{ priceTicks: '110', lots: '3', orders: '1' }], trades: [] }));
    expect(await screen.findByText('Live · seq 4')).toBeInTheDocument();
    expect(screen.getByText((_, el) => el?.tagName === 'TD' && /Spread 5 ticks/.test(el.textContent ?? ''))).toBeInTheDocument();
    expect(screen.getByText('T3.1')).toBeInTheDocument();
  });

  it('falls back to polling when the socket is refused', async () => {
    const { api } = fakeApi({
      'GET /runs': [RUN],
      'GET /runs/demo-01/market/SIM-A': { type: 'snapshot', runId: 'demo-01', symbol: 'SIM-A', seq: '3', status: 'ACTIVE', bids: [{ priceTicks: '99', lots: '1', orders: '1' }], asks: [], trades: [], headSeq: '5', lagSeq: '2', stale: true },
    });
    render(<App api={api} socketFactory={(u) => new FakeSocket(u)} />);
    await waitFor(() => expect(FakeSocket.all.length).toBe(1));
    act(() => FakeSocket.all[0].serverClose(4004));
    expect(await screen.findByText('Polling · seq 3')).toBeInTheDocument();
    expect(await screen.findByText('read model 2 behind')).toBeInTheDocument();
  });

  it('opens one socket and keeps it across re-renders', async () => {
    const { api } = fakeApi({ 'GET /runs': [RUN], 'GET /runs/demo-01/market/SIM-A': { type: 'snapshot', runId: 'demo-01', symbol: 'SIM-A', seq: '3', status: 'ACTIVE', bids: [], asks: [], trades: [], headSeq: '3', lagSeq: '0', stale: false } });
    const factory = (u: string) => new FakeSocket(u);
    const { rerender } = render(<App api={api} socketFactory={factory} />);
    await waitFor(() => expect(FakeSocket.all.length).toBe(1));
    act(() => { FakeSocket.all[0].open(); FakeSocket.all[0].push({ type: 'snapshot', runId: 'demo-01', symbol: 'SIM-A', seq: '3', status: 'ACTIVE', bids: [], asks: [], trades: [] }); });
    rerender(<App api={api} socketFactory={factory} />);
    await screen.findByText('Live · seq 3');
    expect(FakeSocket.all.length).toBe(1);
    expect(FakeSocket.all[0].closedWith).toBeNull();
  });

  it('says when the service is unreachable', async () => {
    const api = new Api('/api/v1', (async () => { throw new TypeError('Failed to fetch'); }) as unknown as typeof fetch);
    render(<App api={api} socketFactory={(u) => new FakeSocket(u)} />);
    expect(await screen.findByRole('alert')).toHaveTextContent('Cannot reach the exchange service');
  });
});
