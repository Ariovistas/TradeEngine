# Plan coverage

How 1.0 maps to the capabilities in the *TradeEngine design plan*.

| ID | Capability | Status in 1.0 |
| --- | --- | --- |
| C01 | Run lifecycle and instrument catalog | Done: manifests, `demo` and `lab` fixtures, draft/active/paused/closed |
| C02 | Participant access and simulated funding | Done: per-account tokens (digests only), rotation and revocation; synthetic genesis balances |
| C03 | Order admission and exact units | Done: strict decimal strings, `long` minor units with checked bounds |
| C04 | Price-time order book | Done |
| C05 | Matching, time-in-force and self-trade policy | Done: GTC, IOC, cancel-newest self-trade prevention |
| C06 | Cancel and atomic replacement | Done |
| C07 | Reservation and settlement algebra | Done, checked by the BigInteger auditor |
| C08 | Sequencer and concurrency admission | Done: single writer per run, row lock, per-token rate limit |
| C09 | Command identity and durable journal | Done: idempotency keys, receipts, hash-chained batches |
| C10 | Snapshots and deterministic recovery | Done: periodic and on-demand snapshots, verified restore, tail replay, corrupt-snapshot fallback |
| C11 | Transactional outbox and Kafka dissemination | Partly: transactional outbox and an ordered relay to the read model and an NDJSON file sink. **No Kafka.** |
| C12 | Order and portfolio query projections | Done: account queries; public depth and tape from a batch-only read model with lag and quarantine |
| C13 | Market-data stream and resynchronisation | Done: WebSocket snapshot plus deltas, gap detection, `resync`, bounded sessions |
| C14 | Scenario generator and replay laboratory | Done: six seeded profiles, pinned trace hashes, CLI and UI scenario lab, journal import |
| C15 | Trading terminal and experiment workspace | Done: React terminal with ladder, depth and price charts, ticket, portfolio, tape with explain, operator tools |
| C16 | Audit, reconciliation and evidence export | Done: independent audit, evidence bundle with HTML report, offline and online verification |
| C17 | Observability, load and operational controls | Mostly: Prometheus metrics, ops overview, relay pause/resume/drain, CLI latency bench. No JMH or k6 suites |
| C18 | Installation, recovery and release integrity | Partly: Dockerfile, compose profiles, CI, recovery drills. No signed releases |

## Not in this repository

Kafka, Spring Security sessions with CSRF, an OpenAPI-generated client, Testcontainers and
Playwright suites, JMH and k6, and signed release artefacts.
