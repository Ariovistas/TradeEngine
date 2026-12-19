import { useCallback, useEffect, useMemo, useState } from 'react';
import { Api } from './lib/api';
import { sortedAsks, sortedBids } from './lib/book';
import type { FeedStatus, SocketFactory } from './lib/feed';
import type { RunSummary } from './lib/types';
import { useMarket } from './lib/useMarket';
import { DepthChart, PriceChart } from './components/Charts';
import { OrderBook } from './components/OrderBook';
import { Operator } from './components/Operator';
import { TradeTape } from './components/TradeTape';
import { Trader } from './components/Trader';

const STATUS_TEXT: Record<FeedStatus, string> = {
  connecting: 'Connecting',
  live: 'Live',
  resyncing: 'Resyncing',
  reconnecting: 'Reconnecting',
  closed: 'Offline',
  unavailable: 'Polling',
};

const DEFAULT_API = new Api();

export function App({ api = DEFAULT_API, socketFactory }: { api?: Api; socketFactory?: SocketFactory }) {
  const [runs, setRuns] = useState<RunSummary[]>([]);
  const [runId, setRunId] = useState<string | null>(null);
  const [symbol, setSymbol] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [pickedPrice, setPickedPrice] = useState<string | null>(null);

  const loadRuns = useCallback(async (select?: string) => {
    try {
      const list = await api.runs();
      setRuns(list);
      setError(null);
      setRunId((cur) => select ?? (cur && list.some((r) => r.runId === cur) ? cur : list[0]?.runId ?? null));
    } catch (e) {
      setError(`Cannot reach the exchange service: ${(e as Error).message}`);
    }
  }, [api]);

  useEffect(() => {
    void loadRuns();
    const t = setInterval(() => void loadRuns(), 5000);
    return () => clearInterval(t);
  }, [loadRuns]);

  const run = runs.find((r) => r.runId === runId);
  useEffect(() => {
    if (!run) return;
    setSymbol((s) => (s && run.instruments.some((i) => i.symbol === s) ? s : run.instruments[0]?.symbol ?? null));
  }, [run]);

  const { book, status, detail, lag } = useMarket(api, runId, symbol, socketFactory);
  const bids = useMemo(() => (book ? sortedBids(book) : []), [book]);
  const asks = useMemo(() => (book ? sortedAsks(book) : []), [book]);
  const instrument = run?.instruments.find((i) => i.symbol === symbol);

  return (
    <div className="app">
      <header className="top">
        <span className="badge" aria-label="Simulation only">SIMULATION ONLY</span>
        <h1>TradeEngine</h1>
        <label>Run
          <select value={runId ?? ''} onChange={(e) => setRunId(e.target.value)} aria-label="Run">
            {runs.length === 0 && <option value="">No runs yet</option>}
            {runs.map((r) => <option key={r.runId} value={r.runId}>{r.runId} ({r.status.toLowerCase()})</option>)}
          </select>
        </label>
        <label>Symbol
          <select value={symbol ?? ''} onChange={(e) => setSymbol(e.target.value)} aria-label="Symbol">
            {run?.instruments.map((i) => <option key={i.symbol} value={i.symbol}>{i.symbol}</option>)}
          </select>
        </label>
        <span className={`pill ${status}`} role="status" aria-live="polite" title={detail}>
          {STATUS_TEXT[status]}{book ? ` · seq ${book.cursor}` : ''}
        </span>
        {lag && lag.lagSeq > 0 && <span className="pill warn" title="The read model is behind the journal">read model {lag.lagSeq} behind</span>}
        {run && <span className="muted small">{run.status.toLowerCase()} · {run.trades} trades · {run.openOrders} open orders</span>}
      </header>
      {error && <p role="alert" className="error banner">{error}</p>}

      <main className="grid">
        <section className="panel book-panel" aria-labelledby="h-book">
          <h2 id="h-book">Order book {symbol && <span className="muted">{symbol}</span>}</h2>
          <OrderBook bids={bids} asks={asks} onPick={setPickedPrice} />
          <h3>Depth</h3>
          <DepthChart bids={bids} asks={asks} />
        </section>

        <section className="panel" aria-labelledby="h-market">
          <h2 id="h-market">Price</h2>
          <PriceChart trades={book?.trades ?? []} />
          <h2>Trade tape</h2>
          {runId && <TradeTape api={api} runId={runId} trades={book?.trades ?? []} />}
          <p className="muted small">Trades execute at the resting order's price. Newest first.</p>
        </section>

        <section className="panel" aria-labelledby="h-trade">
          <h2 id="h-trade">Trade</h2>
          {runId && symbol ? (
            <Trader api={api} runId={runId} symbol={symbol} instrument={instrument}
              cursor={book?.cursor ?? 0} price={pickedPrice} />
          ) : <p className="muted">Pick a run to trade.</p>}
        </section>

        <section className="panel wide" aria-labelledby="h-ops">
          <h2 id="h-ops">Operator</h2>
          <Operator api={api} runId={runId} onRunsChanged={(s) => void loadRuns(s)} />
        </section>
      </main>
      <footer className="muted small">
        Synthetic instruments and accounts only. No real money, no real market data, no connection to any broker or exchange.
      </footer>
    </div>
  );
}
