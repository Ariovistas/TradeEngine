# Changelog

## 1.0.0

TradeEngine grows from the first-slice beta into most of the plan. Still a simulation:
synthetic instruments, synthetic accounts, no connection to any broker, exchange or market feed.

### Engine
- Verified snapshots (SHA-256 body checksum, header, state digest) with restore and tail replay;
  recovery skips damaged snapshots and falls back to an older one or to genesis (C10).
- `MarketView`, a public read model built only from committed batches, with duplicate, gap,
  foreign-run and broken-chain detection and quarantine (C12, C13).
- `MarketDataClient`, the reference implementation of the client sync rule.
- Evidence bundles: deterministic zip with manifest, journal, audit, CSVs, operator actions, an
  HTML report with price charts, and a checksum manifest; offline verification (C16).
- Two new scenario profiles, `burst` and `hotspot`; existing profiles keep their trace hashes.
- CLI: `snapshot`, `market`, `bundle`, `verify-bundle`, `bench` (closed and open loop).

### Service
- WebSocket market data at `/ws/market`: snapshot then one delta per batch, `resync`, origin
  allow-list, bounded sessions and send buffers.
- Transactional outbox relay delivering in sequence order to the read model, with an optional
  NDJSON file sink, pause, resume and drain (C11, without Kafka).
- Scheduled and on-demand snapshots, recovery drills, recovery report.
- Journal import (audited before writing), journal timeline, evidence download and verification.
- Trade explanation endpoint, operations overview, projection status and rebuild.
- Participant token rotation and revocation.
- Per-token rate limiting, security headers (CSP, frame, referrer, permissions), Prometheus metrics
  through Micrometer and Actuator.

### Terminal
- New React and TypeScript terminal replacing the plain HTML page: ladder with depth bars, depth
  and price charts, live WebSocket feed with polling fallback, order ticket with an exact BigInt
  reservation preview and idempotent retry, portfolio and open orders, tape with trade explanations,
  and operator tools (runs, scenario lab, audit and evidence, journal, operations).

### Delivery
- Multi-stage, non-root Dockerfile with a JRE-only health probe; compose profiles for H2,
  PostgreSQL and Prometheus; GitHub Actions CI.
- Demo scripts now import the sample journal and run the snapshot, recovery and evidence drills.
- Sample journals, an evidence bundle and its report in `samples/`.
- Docs: architecture, API, operations runbook, testing, benchmarks, threat model, plan coverage.
- Tests: 44 to 329 (256 engine, 29 service, 44 terminal).

### Fixed
- Found while driving the new terminal in a real browser: creating a new API client on every render
  made the WebSocket reconnect in a loop. Fixed, with a regression test.

## 0.1.0-beta

First light beta of the TradeEngine plan: the plan's first slice end to end.

- Deterministic matching engine: price-time order books, GTC and IOC, cancel, atomic replace,
  self-trade prevention, run lifecycle, cash and share reservations, exact integer money.
- Slow list-based reference matcher and a differential runner (hypothesis H01).
- Hash-chained journal, independent BigInteger auditor with full re-execution, JSONL export.
- Seeded scenario generator with four profiles.
- Command-line tool: worked example, scenarios, oracle comparison, offline audit.
- Spring Boot exchange service: single writer per run, durable commands with idempotency keys,
  restart recovery from the journal, outbox rows, H2 by default and a PostgreSQL profile.
- Browser terminal (plain HTML and JavaScript) and a scripted walkthrough with a restart check.
