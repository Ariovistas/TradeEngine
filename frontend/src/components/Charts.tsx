import type { Level, Trade } from '../lib/types';
import { cumulative, linePath, priceSeries } from '../lib/book';

const W = 420;
const H = 150;

/** Cumulative depth on each side of the touch. Bids step down to the left, asks step up to the right. */
export function DepthChart({ bids, asks }: { bids: Level[]; asks: Level[] }) {
  const cb = cumulative(bids);
  const ca = cumulative(asks);
  if (!cb.length && !ca.length) return <p className="muted chart-empty">No resting orders yet.</p>;
  const prices = [...cb, ...ca].map((p) => p.price);
  const [p0, p1] = [Math.min(...prices), Math.max(...prices)];
  const maxTotal = Math.max(1, ...cb.map((p) => p.total), ...ca.map((p) => p.total));
  const x = (p: number) => 4 + (p1 === p0 ? (W - 8) / 2 : ((p - p0) / (p1 - p0)) * (W - 8));
  const y = (t: number) => H - 18 - (t / maxTotal) * (H - 30);
  const area = (pts: { price: number; total: number }[]) =>
    pts.length ? `M${x(pts[0].price)},${H - 18} ` + pts.map((p) => `L${x(p.price)},${y(p.total)}`).join(' ') +
      ` L${x(pts[pts.length - 1].price)},${H - 18} Z` : '';
  return (
    <svg viewBox={`0 0 ${W} ${H}`} className="chart" role="img"
      aria-label={`Depth chart: ${cb.length} bid levels, ${ca.length} ask levels, deepest side ${maxTotal} lots`}>
      <path d={area(cb)} className="depth-bid" />
      <path d={area(ca)} className="depth-ask" />
      <line x1="0" x2={W} y1={H - 18} y2={H - 18} className="axis" />
      <text x="4" y={H - 4} className="tick">{p0}</text>
      <text x={W - 4} y={H - 4} className="tick" textAnchor="end">{p1}</text>
      <text x={W - 4} y="12" className="tick" textAnchor="end">{maxTotal} lots</text>
    </svg>
  );
}

/** Last-trade price by sequence number. */
export function PriceChart({ trades }: { trades: Trade[] }) {
  const series = priceSeries(trades);
  if (series.length < 2) return <p className="muted chart-empty">The chart starts after two trades.</p>;
  const prices = series.map((p) => p.price);
  const last = series[series.length - 1];
  const first = series[0];
  const d = linePath(series.map((p) => ({ x: p.seq, y: p.price })), W, H - 44);
  const up = last.price >= first.price;
  return (
    <svg viewBox={`0 0 ${W} ${H}`} className="chart" role="img"
      aria-label={`Price chart: ${series.length} trades from ${first.price} to ${last.price} ticks`}>
      <line x1="0" x2={W} y1="20" y2="20" className="axis" />
      <line x1="0" x2={W} y1={H - 22} y2={H - 22} className="axis" />
      <g transform="translate(0 22)">
        <path d={d} className={up ? 'line up' : 'line down'} fill="none" />
      </g>
      <text x="4" y={H - 4} className="tick">seq {first.seq}</text>
      <text x={W - 4} y={H - 4} className="tick" textAnchor="end">seq {last.seq}</text>
      <text x="4" y="12" className="tick">high {Math.max(...prices)} · low {Math.min(...prices)}</text>
      <text x={W - 4} y="12" className={up ? 'tick up' : 'tick down'} textAnchor="end">last {last.price}</text>
    </svg>
  );
}
