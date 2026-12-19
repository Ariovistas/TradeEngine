import { useState } from 'react';
import type { Api } from '../lib/api';
import type { Explain, Trade } from '../lib/types';

/** Newest trades first. "Why this price?" asks the server to explain a trade from the journal. */
export function TradeTape({ api, runId, trades }: { api: Api; runId: string; trades: Trade[] }) {
  const [explain, setExplain] = useState<Explain | null>(null);
  const [error, setError] = useState<string | null>(null);
  const open = async (t: Trade) => {
    setError(null);
    try {
      setExplain(await api.explain(runId, t.tradeId));
    } catch (e) {
      setError((e as Error).message);
    }
  };
  return (
    <div>
      <table className="tape" aria-label="Trade tape">
        <thead><tr><th scope="col" className="num">Seq</th><th scope="col">Trade</th><th scope="col" className="num">Lots</th><th scope="col" className="num">Price</th><th scope="col">Aggressor</th><th scope="col"><span className="sr-only">Explain</span></th></tr></thead>
        <tbody>
          {trades.length === 0 && <tr><td colSpan={6} className="muted">No trades yet.</td></tr>}
          {trades.slice(0, 15).map((t) => (
            <tr key={t.tradeId} className={t.aggressorSide === 'BUY' ? 'bid' : 'ask'}>
              <td className="num muted">{t.seq}</td>
              <td className="mono">{t.tradeId}</td>
              <td className="num">{t.lots}</td>
              <td className="num">{t.priceTicks}</td>
              <td>{t.aggressorSide === 'BUY' ? 'Buyer' : 'Seller'}</td>
              <td><button type="button" className="link" onClick={() => open(t)}>Why this price?</button></td>
            </tr>
          ))}
        </tbody>
      </table>
      {error && <p role="alert" className="error">{error}</p>}
      {explain && (
        <aside className="explain" aria-label={`Explanation for trade ${explain.tradeId}`}>
          <header>
            <h3>Trade {explain.tradeId} at {explain.priceTicks}</h3>
            <button type="button" className="link" onClick={() => setExplain(null)}>Close</button>
          </header>
          <p>{explain.explanation}</p>
          <dl className="kv">
            <dt>Resting (maker)</dt><dd>{explain.maker.side} limit {explain.maker.limitTicks}, accepted at seq {explain.maker.acceptedSeq}</dd>
            <dt>Incoming (taker)</dt><dd>{explain.taker.side} limit {explain.taker.limitTicks}, accepted at seq {explain.taker.acceptedSeq}</dd>
            <dt>Price improvement</dt><dd>{explain.priceImprovementTicks} tick{explain.priceImprovementTicks === '1' ? '' : 's'} ({explain.priceImprovementMinor} minor units) for the taker</dd>
            <dt>Rule</dt><dd>{explain.rule}</dd>
          </dl>
        </aside>
      )}
    </div>
  );
}
