import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { ApiError, newKey, type Api, type NewOrder } from '../lib/api';
import { reservePreview } from '../lib/book';
import type { Instrument, Order, Portfolio, Receipt } from '../lib/types';

interface Props {
  api: Api;
  runId: string;
  symbol: string;
  instrument: Instrument | undefined;
  cursor: number;
  price: string | null;
}

/**
 * The participant side: sign in with a participant token (kept in memory only), place and cancel
 * orders, and see the account. The server owns every balance and outcome; nothing is optimistic.
 * A submission that never got an answer can be retried with the same idempotency key, which returns
 * the original receipt instead of placing a second order.
 */
export function Trader({ api, runId, symbol, instrument, cursor, price }: Props) {
  const [token, setToken] = useState('');
  const [account, setAccount] = useState<string | null>(null);
  const [who, setWho] = useState<string>('Paste a participant token from run creation. It stays in this tab only.');
  const [side, setSide] = useState<'BUY' | 'SELL'>('BUY');
  const [limit, setLimit] = useState('100');
  const [lots, setLots] = useState('1');
  const [tif, setTif] = useState<'GTC' | 'IOC'>('GTC');
  const [receipt, setReceipt] = useState<Receipt | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [pending, setPending] = useState<{ key: string; order: NewOrder } | null>(null);
  const [busy, setBusy] = useState(false);
  const [portfolio, setPortfolio] = useState<Portfolio | null>(null);
  const [orders, setOrders] = useState<Order[]>([]);

  useEffect(() => {
    setToken('');
    setAccount(null);
    setPortfolio(null);
    setOrders([]);
    setReceipt(null);
    setPending(null);
  }, [runId]);

  useEffect(() => { if (price) setLimit(price); }, [price]);

  const refresh = useCallback(async () => {
    if (!account || !token) return;
    try {
      const [p, o] = await Promise.all([api.portfolio(runId, account, token), api.orders(runId, account, token)]);
      setPortfolio(p);
      setOrders(o.orders.filter((x) => x.status === 'OPEN'));
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        setAccount(null);
        setWho('That token is no longer valid for this run (rotated or revoked).');
      }
    }
  }, [api, runId, account, token]);

  useEffect(() => { void refresh(); }, [refresh, cursor]);

  const login = async (e: FormEvent) => {
    e.preventDefault();
    try {
      const w = await api.whoami(runId, token.trim());
      if (w.role !== 'participant' || !w.accountId) throw new Error('That is not a participant token.');
      setToken(token.trim());
      setAccount(w.accountId);
      setWho(`Trading as account ${w.accountId}.`);
    } catch (err) {
      setAccount(null);
      setWho(err instanceof ApiError && err.status === 401 ? 'Token not recognised for this run.' : (err as Error).message);
    }
  };

  const send = async (key: string, order: NewOrder) => {
    setBusy(true);
    setError(null);
    try {
      const r = await api.submit(runId, token, key, order);
      setReceipt(r);
      setPending(null);
      void refresh();
    } catch (err) {
      if (err instanceof ApiError && !err.retryable && err.status < 500) {
        setPending(null);
        setError(`${err.code ?? err.status}: ${err.message}`);
      } else {
        setPending({ key, order });
        setError('No answer from the server. Retrying with the same key cannot place the order twice.');
      }
    } finally {
      setBusy(false);
    }
  };

  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (!account) return;
    void send(newKey('order'), { accountId: account, symbol, side, limitTicks: limit, lots, tif });
  };

  const cancel = async (orderId: string) => {
    try {
      const r = await api.cancel(runId, token, newKey('cancel'), orderId);
      setReceipt(r);
      void refresh();
    } catch (err) {
      setError((err as Error).message);
    }
  };

  const preview = instrument ? reservePreview(side, limit, lots, instrument.lotSize, instrument.tickValueMinor) : null;

  return (
    <div className="trader">
      <form onSubmit={login} className="row">
        <label>Participant token
          <input type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)}
            placeholder="te_..." />
        </label>
        <button type="submit" disabled={!token}>Use token</button>
      </form>
      <p className="muted" role="status">{who}</p>

      <form onSubmit={submit} aria-label="Order ticket">
        <fieldset disabled={!account || busy}>
          <legend>New {symbol} order</legend>
          <div className="seg" role="radiogroup" aria-label="Side">
            {(['BUY', 'SELL'] as const).map((s) => (
              <button key={s} type="button" role="radio" aria-checked={side === s}
                className={side === s ? `on ${s.toLowerCase()}` : ''} onClick={() => setSide(s)}>{s === 'BUY' ? 'Buy' : 'Sell'}</button>
            ))}
          </div>
          <label>Limit (ticks)<input inputMode="numeric" value={limit} onChange={(e) => setLimit(e.target.value)} /></label>
          <label>Lots<input inputMode="numeric" value={lots} onChange={(e) => setLots(e.target.value)} /></label>
          <label>Time in force
            <select value={tif} onChange={(e) => setTif(e.target.value as 'GTC' | 'IOC')}>
              <option value="GTC">GTC (rests until cancelled)</option>
              <option value="IOC">IOC (fill now or cancel the rest)</option>
            </select>
          </label>
          {preview && <p className={preview.ok ? 'muted' : 'error'}>{preview.text}</p>}
          <button type="submit" className={side === 'BUY' ? 'buy' : 'sell'} disabled={!preview?.ok}>
            Submit {side === 'BUY' ? 'buy' : 'sell'}
          </button>
          {pending && <button type="button" onClick={() => send(pending.key, pending.order)}>Retry with the same key</button>}
        </fieldset>
      </form>
      {error && <p role="alert" className="error">{error}</p>}
      {receipt && (
        <p role="status" className={receipt.outcome === 'ACCEPTED' ? 'ok' : 'error'}>
          Seq {receipt.seq}: {receipt.command} {receipt.outcome.toLowerCase()}
          {receipt.reason ? ` (${receipt.reason})` : ''}
          {receipt.fills && receipt.fills.length > 0 ? `, ${receipt.fills.length} fill${receipt.fills.length > 1 ? 's' : ''} for ${receipt.filledLots} lots` : ''}
          {receipt.status ? `, order ${receipt.status.toLowerCase()}` : ''}.
        </p>
      )}

      {portfolio && (
        <>
          <h3>Account {portfolio.accountId}</h3>
          <dl className="kv">
            <dt>Cash available</dt><dd className="num">{portfolio.cashAvailable}</dd>
            <dt>Cash reserved</dt><dd className="num">{portfolio.cashReserved}</dd>
            {Object.entries(portfolio.shares).map(([sym, s]) => (
              <div key={sym} className="kv-pair"><dt>{sym}</dt><dd className="num">{s.available} free · {s.reserved} reserved</dd></div>
            ))}
          </dl>
          <h3>Open orders</h3>
          <table aria-label="Open orders">
            <thead><tr><th scope="col">Order</th><th scope="col">Symbol</th><th scope="col">Side</th><th scope="col" className="num">Limit</th><th scope="col" className="num">Left</th><th scope="col"><span className="sr-only">Cancel</span></th></tr></thead>
            <tbody>
              {orders.length === 0 && <tr><td colSpan={6} className="muted">None</td></tr>}
              {orders.slice(0, 12).map((o) => (
                <tr key={o.orderId}>
                  <td className="mono" title={o.orderId}>{o.orderId.slice(o.orderId.lastIndexOf(':') + 1)}</td><td>{o.symbol}</td><td>{o.side}</td><td className="num">{o.limitTicks}</td>
                  <td className="num">{o.remainingLots}/{o.originalLots}</td>
                  <td><button type="button" className="link" onClick={() => cancel(o.orderId)}>Cancel</button></td>
                </tr>
              ))}
            </tbody>
          </table>
          {orders.length > 12 && <p className="muted small">and {orders.length - 12} more</p>}
        </>
      )}
    </div>
  );
}
