import { useEffect, useState } from 'react';
import type { Api } from './api';
import { fromSnapshot, type BookState } from './book';
import { MarketFeed, type FeedStatus, type SocketFactory } from './feed';

/**
 * The book for one run and symbol: live over the WebSocket, or polled from the read model when the
 * socket is unavailable. Responses for a run or symbol the user has since left are dropped.
 */
export function useMarket(api: Api, runId: string | null, symbol: string | null, factory?: SocketFactory) {
  const [book, setBook] = useState<BookState | null>(null);
  const [status, setStatus] = useState<FeedStatus>('closed');
  const [detail, setDetail] = useState<string | undefined>();
  const [lag, setLag] = useState<{ lagSeq: number; stale: boolean } | null>(null);

  useEffect(() => {
    if (!runId || !symbol) return;
    let alive = true;
    setBook(null);
    let poll: ReturnType<typeof setInterval> | null = null;
    const pollOnce = async () => {
      try {
        const s = await api.market(runId, symbol);
        if (!alive) return;
        setLag({ lagSeq: Number(s.lagSeq ?? 0), stale: Boolean(s.stale) });
        if (poll) setBook(fromSnapshot(s));
      } catch {
        /* the header shows the feed status; a failed poll just tries again */
      }
    };
    const feed = new MarketFeed(runId, symbol, {
      onBook: (b) => { if (alive) setBook(b); },
      onStatus: (s, d) => {
        if (!alive) return;
        setStatus(s);
        setDetail(d);
        if (s === 'unavailable' && !poll) {
          poll = setInterval(pollOnce, 2000);
          void pollOnce();
        }
      },
    }, factory);
    feed.start();
    const lagTimer = setInterval(pollOnce, 3000);
    void pollOnce();
    return () => {
      alive = false;
      feed.stop();
      clearInterval(lagTimer);
      if (poll) clearInterval(poll);
    };
  }, [api, runId, symbol, factory]);

  return { book, status, detail, lag };
}
