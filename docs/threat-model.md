# Threat model

TradeEngine is a local simulator. It holds no real money, reaches no market and stores no personal
data. The threats that matter are the ones that would make the simulation **lie**: a balance that
appears from nowhere, a history that was quietly changed, a client that shows a book that is not
the real one, or one participant acting for another.

| Threat | What stops it | Tested by |
| --- | --- | --- |
| A participant trades or reads another account | Tokens are scoped to one account in one run; digests only are stored | `ExchangeServiceTest` token scoping |
| A retried request places a second order | Idempotency keys with saved receipts; same key + different body is refused | concurrent-retry and failpoint tests |
| A crash between apply and commit leaves memory ahead of the database | Any failure drops memory and rebuilds from the journal before answering | failpoints before and after commit |
| Money or shares created or destroyed | Reservations algebra in the engine; BigInteger conservation in the auditor | `AuditorTest`, `PropertyTest` (60 seeded chaos traces) |
| A journal edited on disk | Hash chain plus full re-execution on start; the run is held if they disagree | tampered-journal test |
| A forged journal uploaded | Import audits the whole journal before writing anything | `aTamperedJournalIsRefusedOnImport` |
| A damaged snapshot restored | SHA-256 over the body, header check, state digest; bad snapshots are skipped | `SnapshotTest`, corrupt-snapshot service test |
| A client shows a stale or patched book | Deltas apply only at `cursor + 1`; gaps force a resync; read model quarantines a broken chain | `MarketDataClientTest`, `book.test.ts`, WebSocket test |
| An evidence bundle edited after export | Checksum manifest over every file plus a re-audit | `EvidenceBundleTest`, evidence service test |
| Request flooding | Per-token token bucket on writes, bounded WebSocket sessions and send buffers | `RateLimitTest` |
| Script injection in the browser | React escapes text; strict CSP (`script-src 'self'`), `X-Frame-Options: DENY`, `nosniff` | security header test |
| Cross-site WebSocket use | Origin allow-list on `/ws/market` | foreign-origin test |

## Out of scope, on purpose

- **Network exposure.** The service binds to `127.0.0.1`. There is no TLS, no login session and no
  CSRF token; bearer tokens live in page memory only. Do not put it on a public network.
- **An attacker with database write access** can write a different but internally consistent
  history and re-hash it. Re-execution catches forged balances, not a different valid history.
  Signing the journal head would close that gap and is listed as future work.
- **H2 file mode** can lose the last moment of commits on a hard crash. The PostgreSQL profile is the
  durable path.
