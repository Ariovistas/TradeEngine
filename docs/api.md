# API reference

Base URL `http://127.0.0.1:8074/api/v1`. All amounts and counts are **decimal strings**; the service
refuses JSON numbers, signs, decimals and leading zeros in those fields. Errors look like
`{"code": "INVALID_FIELD", "message": "...", "retryable": "false"}`.

Tokens: `Authorization: Bearer <token>`. The operator token comes from `TRADEENGINE_ADMIN_TOKEN`
(or a random one written to `data/admin.token`). Participant tokens are returned once when a run is
created or imported; only their SHA-256 digests are stored.

## Public (no token)

| Method | Path | What it returns |
| --- | --- | --- |
| GET | `/health` | `UP`, plus any run held for review |
| GET | `/runs` | All runs with status, head seq, instruments |
| GET | `/runs/{run}` | One run |
| GET | `/runs/{run}/book/{symbol}?levels=N` | Depth from the engine |
| GET | `/runs/{run}/market/{symbol}` | Depth and tape from the read model, with `headSeq`, `lagSeq`, `stale` |
| GET | `/runs/{run}/trades` | Public tape (no account ids) |
| GET | `/runs/{run}/trades/{tradeId}/explain` | Maker, taker, rule and price improvement for one trade |
| GET | `/scenario-profiles` | `passive`, `crossing`, `cancel-heavy`, `mixed`, `burst`, `hotspot` |

## Participant (own account only)

| Method | Path | Notes |
| --- | --- | --- |
| GET | `/runs/{run}/whoami` | Role and account |
| POST | `/runs/{run}/orders` | `Idempotency-Key` required. Body: `accountId, symbol, side, limitTicks, lots, tif` |
| POST | `/runs/{run}/orders/{orderId}/cancel` | `Idempotency-Key` required |
| POST | `/runs/{run}/orders/{orderId}/replace` | Atomic cancel and replace; loses time priority |
| GET | `/runs/{run}/receipts/{key}` | Look up a receipt after an unknown outcome |
| GET | `/runs/{run}/accounts/{acct}/portfolio` | Cash and shares, available and reserved |
| GET | `/runs/{run}/accounts/{acct}/orders` | The account's orders |

Write endpoints are rate limited per token (token bucket; default 300 per second, burst 600).
Over the limit: `429 RATE_LIMITED` with `Retry-After`.

## Operator

| Method | Path | Notes |
| --- | --- | --- |
| POST | `/runs` | `{"fixture": "demo" or "lab", "runId": "..."}` or a full manifest |
| POST | `/runs/{run}/lifecycle` | `ACTIVATE`, `PAUSE`, `RESUME`, `CLOSE` |
| POST | `/runs/{run}/scenarios` | `{"profile", "seed", "commands"}`, seeded synthetic workload |
| GET | `/runs/{run}/audit` | Independent audit: hash chain, BigInteger conservation, reservations, full re-execution |
| GET | `/runs/{run}/export` | Journal as NDJSON |
| GET | `/runs/{run}/journal?afterSeq&limit` | Paged journal timeline |
| GET | `/runs/{run}/evidence` | Evidence bundle (zip) |
| POST | `/evidence/verify` | Upload a bundle (`application/zip`); every checksum and a full re-audit |
| POST | `/runs/import` | Upload an NDJSON journal; audited before anything is written |
| POST, GET | `/runs/{run}/snapshots` | Take one now; list them |
| POST | `/runs/{run}/recover` | Recovery drill: rebuild from the newest good snapshot and replay the tail |
| GET | `/runs/{run}/recovery` | Result of the last recovery |
| GET | `/runs/{run}/projection` | Read-model head, lag and quarantine state |
| POST | `/runs/{run}/projection/rebuild` | Rebuild the read model from the journal |
| POST | `/ops/relay/{pause,resume,drain}` | Outbox relay controls (pause to watch the read model lag) |
| GET | `/ops/overview` | Every run's head, lag, snapshot, hold; relay state; recent operator actions |
| GET | `/runs/{run}/participants` | Accounts with revoked or rotated tokens |
| POST | `/runs/{run}/participants/{acct}/rotate` | New token; the old one stops working |
| POST | `/runs/{run}/participants/{acct}/revoke` | Token stops working |

## WebSocket market data

`ws://127.0.0.1:8074/ws/market?runId=<run>&symbol=<symbol>`. Browser origins must be in
`tradeengine.ws.allowed-origins` (env `TRADEENGINE_WS_ALLOWED_ORIGINS`).

1. The server sends `{"type": "snapshot", "seq": "S", "bids": [...], "asks": [...], "trades": [...]}`.
2. Then one `{"type": "delta", "fromSeq": "S+1", "toSeq": "S+1", "bids": [...], "asks": [...], "trades": [...]}`
   per committed batch. A level with `"lots": "0"` is removed.
3. Send the text `resync` at any time to get a fresh snapshot.

Close codes: `4004` unknown run or symbol, `4029` too many sessions, `4008` the client fell too far
behind (reconnect and resync).

## Metrics

`/actuator/prometheus` exposes `tradeengine_commands_committed_total{outcome}`,
`tradeengine_commit_seconds` (histogram), `tradeengine_commands_idempotent_replays_total`,
`tradeengine_outbox_pending`, `tradeengine_outbox_relayed_total`, `tradeengine_recovery_seconds`,
`tradeengine_snapshot_seconds`, `tradeengine_http_rate_limited_total`, `tradeengine_ws_sessions`, `tradeengine_runs_held` and
more. Run ids are never used as metric labels.
