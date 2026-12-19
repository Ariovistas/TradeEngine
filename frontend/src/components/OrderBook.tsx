import type { Level } from '../lib/types';
import { spread } from '../lib/book';

interface Props { bids: Level[]; asks: Level[]; levels?: number; onPick?: (price: string) => void }

/** A price ladder: asks above, bids below, best prices meeting in the middle, bars sized by lots. */
export function OrderBook({ bids, asks, levels = 10, onPick }: Props) {
  const b = bids.slice(0, levels);
  const a = asks.slice(0, levels);
  const max = Math.max(1, ...b.map((l) => Number(l.lots)), ...a.map((l) => Number(l.lots)));
  const s = spread(bids, asks);
  const row = (l: Level, side: 'bid' | 'ask') => (
    <tr key={side + l.priceTicks} className={side}>
      <td className="num">
        {onPick ? <button type="button" className="link" onClick={() => onPick(l.priceTicks)}
          aria-label={`Use price ${l.priceTicks}`}>{l.priceTicks}</button> : l.priceTicks}
      </td>
      <td className="num bar-cell">
        <span className="bar" style={{ width: `${(Number(l.lots) / max) * 100}%` }} aria-hidden="true" />
        <span className="bar-label">{l.lots}</span>
      </td>
      <td className="num muted">{l.orders}</td>
    </tr>
  );
  return (
    <table className="ladder" aria-label="Order book">
      <thead><tr><th scope="col" className="num">Price (ticks)</th><th scope="col" className="num">Lots</th><th scope="col" className="num">Orders</th></tr></thead>
      <tbody>
        {a.length === 0 && <tr className="ask"><td colSpan={3} className="muted">No asks</td></tr>}
        {[...a].reverse().map((l) => row(l, 'ask'))}
        <tr className="spread-row">
          <td colSpan={3}>
            {s.spread === null ? 'One-sided book' : <>Spread <strong>{s.spread}</strong> tick{s.spread === 1 ? '' : 's'} · mid {s.mid}</>}
          </td>
        </tr>
        {b.map((l) => row(l, 'bid'))}
        {b.length === 0 && <tr className="bid"><td colSpan={3} className="muted">No bids</td></tr>}
      </tbody>
    </table>
  );
}
