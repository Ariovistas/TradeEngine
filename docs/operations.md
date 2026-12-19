# Operations runbook

Everything here is local and synthetic. The operator token is a value you choose for your own
machine (`TRADEENGINE_ADMIN_TOKEN`); the demo scripts generate a throwaway one per session.

## Start and stop

```bash
./mvnw -B package -DskipTests
export TRADEENGINE_ADMIN_TOKEN=pick-a-long-local-value
java -jar exchange-service/target/tradeengine-exchange.jar --tradeengine.data-dir=./data
```

`GET /api/v1/health` answers `503 RECOVERING` until every run has been rebuilt, then `200 UP`.
Stopping is safe at any time: every acknowledged command is already in the journal.

| Setting | Env | Default | Meaning |
| --- | --- | --- | --- |
| `tradeengine.admin-token` | `TRADEENGINE_ADMIN_TOKEN` | random, written to `data/admin.token` | Operator bearer token |
| `tradeengine.data-dir` | | `./data` | H2 files, outbox file sink |
| `tradeengine.snapshot.every` | `TRADEENGINE_SNAPSHOT_EVERY` | `1000` | Snapshot every N batches (0 = only on request) |
| `tradeengine.outbox.poll-ms` | | `1000` | Relay safety poll; commits also wake it at once |
| `tradeengine.outbox.file-sink` | | `false` | Append every batch to `data/outbox/<run>.ndjson` |
| `tradeengine.ws.allowed-origins` | `TRADEENGINE_WS_ALLOWED_ORIGINS` | localhost:8074 and :5173 | Browser origins for `/ws/market` |
| `tradeengine.rate-limit.per-second` / `.burst` | | `300` / `600` | Per-token write limit |
| `spring.profiles.active=postgres` | `SPRING_PROFILES_ACTIVE` | | PostgreSQL 16 instead of H2 |

## Drills

**Recovery drill.** `POST /runs/{run}/recover` (or *Operator → Operations → Recovery drill*). The
answer says which snapshot it started from, how many batches it replayed and which snapshots it
skipped and why. Then `GET /runs/{run}/audit` should still say `ok: true` with
`liveMatchesReplay: true`.

**Corrupt snapshot.** Snapshots carry a SHA-256 of their body plus a state digest. A damaged one is
skipped during recovery (`skippedSnapshots` names it) and the run falls back to an older snapshot
or to genesis. `ServiceOpsTest` corrupts one on purpose to prove this.

**Read model lag.** `POST /ops/relay/pause`, place a few orders, and watch
`GET /runs/{run}/market/{symbol}` report `lagSeq > 0` and `stale: true` while the engine book
(`/book/...`) moves on. `POST /ops/relay/resume` and the lag returns to 0 in order, with no gaps.

**Quarantine.** If the read model ever receives a batch whose `prevHash` does not match, it stops and
reports `quarantine`. `POST /runs/{run}/projection/rebuild` rebuilds it from the journal.

**Evidence.** `GET /runs/{run}/evidence` downloads a zip with the manifest, the full journal, an
audit, CSVs of trades, orders, balances and commands, operator actions, an HTML report, and a
checksum manifest. `POST /evidence/verify` (or `java -jar engine-core/target/tradeengine-core.jar
verify-bundle FILE`) checks every checksum and re-audits the journal inside.

**Import.** `POST /runs/import` with an NDJSON journal (for example one written by the CLI's
`scenario --journal`). The whole journal is audited first; a single altered field means
`400 JOURNAL_REJECTED` and nothing is written. Imported runs get fresh participant tokens.

## Tokens

- `POST /runs/{run}/participants/{acct}/rotate` issues a new token; the old one stops at once.
- `POST /runs/{run}/participants/{acct}/revoke` stops the token without a replacement.
- Tokens are shown once. Only digests are stored, so a lost token can only be rotated.

## Watching it

- `GET /ops/overview`: every run's head, read-model lag, newest snapshot, hold reason, last
  recovery, relay state, open sockets and the last operator actions.
- `GET /actuator/prometheus`: counters and histograms listed in [api.md](api.md#metrics).
  `docker compose --profile observability up` starts Prometheus already scraping it.

## A run is held

A held run accepts no commands. `/health` lists it and `/ops/overview` shows the reason, typically
a journal whose re-execution does not match its stored hashes. Export the journal, run
`tradeengine-core.jar audit` on it to see the first bad batch, and keep the data directory for
inspection. The engine never repairs a journal on its own.
