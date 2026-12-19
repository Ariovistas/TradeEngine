# TradeEngine

![Version 1.0](https://img.shields.io/badge/version-1.0.0-blue) ![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white) ![Spring Boot](https://img.shields.io/badge/Spring_Boot-4-6DB33F?logo=springboot&logoColor=white) ![React](https://img.shields.io/badge/React-19-61DAFB?logo=react&logoColor=black) ![Tests: 329](https://img.shields.io/badge/tests-329_passing-brightgreen) ![License: MIT](https://img.shields.io/badge/license-MIT-blue)

A deterministic **stock exchange simulator** you can run on a laptop: price-time order books, exact
cash and share reservations, a hash-chained journal, snapshots and crash-safe recovery, a live
WebSocket market-data feed, a React trading terminal, and an independent auditor that re-executes
every command and proves that no money or shares appeared or vanished.

> **SIMULATION ONLY.** Synthetic instruments (`SIM-A`, `SIM-B`, `SIM-C`), synthetic accounts and
> simulated matching. No broker, exchange, bank or market data feed is connected, and nothing here
> can place a real order. Nothing in this project is investment advice.

![The TradeEngine terminal: order book with depth bars, depth chart, price chart, trade tape, order ticket and portfolio](docs/screenshots/terminal.png)

## Highlights

- **A matching engine you can prove.** Plain Java with no dependencies. Every command becomes a
  sealed batch with a hash chain. A slow `BigInteger` reference matcher agrees with it event by
  event over 60 seeded chaos traces and all 6,561 four-command traces on a tiny book.
- **Durable by design.** One writer per run, one database transaction per command, idempotency keys
  with saved receipts, and failure injection before and after the commit to prove a retry never
  places a second order.
- **Snapshots and recovery drills.** Verified snapshots (checksum, header, state digest), tail
  replay, and automatic fallback past a corrupt snapshot. One click in the terminal runs the drill.
- **Live market data with honest sequencing.** A transactional outbox feeds a read model built only
  from committed batches. Clients apply a delta only at `cursor + 1`; a gap means resync, never a
  guess. Pause the relay and watch the lag appear.
- **Evidence you can hand to someone.** Download a zip with the journal, audit, CSVs and an HTML
  report, and verify it anywhere with one command. Import any journal back and it is audited before
  a single row is written.
- **A real terminal.** React and TypeScript: ladder with depth bars, depth and price charts, order
  ticket with an exact reservation preview, portfolio, tape with "why this price?", and operator
  tools for scenarios, audits, the journal and operations.
- **Operable.** Prometheus metrics, an operations overview, per-token rate limits, strict security
  headers, token rotation and revocation, Docker, compose profiles and CI.

## Architecture

```mermaid
flowchart LR
  UI[React terminal] -- REST --> API[exchange-service<br/>Spring Boot]
  UI <-- snapshot + deltas --> WS[/ws/market/]
  API --> RW[RunWriter<br/>single writer per run]
  RW --> ENG[engine-core<br/>books, reservations,<br/>hash-chained batches]
  RW -- command + receipt +<br/>batch + outbox row,<br/>one transaction --> DB[(H2 or PostgreSQL)]
  DB --> REL[Outbox relay] --> MV[Read model<br/>batches only] --> WS
  API --> AUD[Auditor + evidence]
  SNAP[Snapshots] --> DB
```

More in [docs/architecture.md](docs/architecture.md): the command path, the resync rule and the
recovery flow.

## Quick start

You need **Java 21**. Maven comes with the repository (`./mvnw`). Node 22 is only needed to work on
the terminal; its built files are already in the service.

```bash
./mvnw -B package -DskipTests
scripts/demo.sh            # Windows: powershell -ExecutionPolicy Bypass -File scripts\demo.ps1
```

The demo runs the plan's worked example on the engine alone, starts the service on a fresh data
folder, drives a scripted walkthrough over HTTP, restarts the service and checks every run came
back unchanged, imports the sample journal, takes a snapshot, runs a recovery drill, downloads and
verifies an evidence bundle, and finally creates a run for you and prints a throwaway operator
token and two participant tokens. Open **http://127.0.0.1:8074/**.

### With Docker

```bash
export TRADEENGINE_ADMIN_TOKEN=pick-a-long-local-value
docker compose up --build                          # H2 file database, http://127.0.0.1:8074/
docker compose --profile postgres up --build       # PostgreSQL 16, http://127.0.0.1:8075/
docker compose --profile observability up          # adds Prometheus on http://127.0.0.1:9090/
```

The image is multi-stage (Node builds the terminal, the JDK builds the jars, the runtime is a JRE),
runs as a non-root user, works with a read-only root file system and has a JRE-only health check.

### Working on the terminal

```bash
java -jar exchange-service/target/tradeengine-exchange.jar   # API on :8074
cd frontend && npm ci && npm run dev                         # Vite on :5173, proxies /api and /ws
npm run lint && npm test && npm run build                    # build writes into the service's static folder
```

## A tour

| | |
| --- | --- |
| ![Trade explanation](docs/screenshots/explain.png) | **Why this price?** Any trade on the tape can be explained from the journal: which order rested, which one crossed it, the rule, and how much price improvement the taker kept. |
| ![Audit](docs/screenshots/audit.png) | **Independent audit.** Hash chain, BigInteger conservation of every asset, reservations against open orders, and a full re-execution that must reach the same digest as the live engine. |
| ![Operations](docs/screenshots/operations.png) | **Operations.** Snapshots, recovery drills, relay pause and drain, read-model lag per run, and a log of every operator action. |
| ![Journal](docs/screenshots/journal.png) | **Journal.** Every command, accepted or rejected, with its events and the hash link to the batch before it. |
| ![Evidence report](docs/screenshots/evidence-report.png) | **Evidence report.** The HTML report inside every evidence bundle: integrity, conservation, balances, a price chart per instrument and the latest trades. |

## The worked example

The plan's first scenario: A has 1000 cash, B has 10 shares. B sells 4 at 100, A buys 6 at 105, A
cancels the rest.

```
Step                      A available    A reserved       B cash  B shares (A/R)
Genesis                          1000             0            0          10 / 0
B sells 4 @100                   1000             0            0           6 / 4
A buys 6 @105                     370           630            0           6 / 4
Fill 4 @100                       390           210          400           6 / 0
A cancels remaining 2             600             0          400           6 / 0

Why 390 and 210: A reserved 6 x 105 = 630. Four shares traded at the resting price 100,
so 4 x 105 = 420 left the reserve, 400 went to B and the 20 of price improvement came back.

Cancel again with a new command: REJECTED (ORDER_NOT_OPEN), nothing released twice.

Audit: OK
  total cash 1000 (genesis 1000), total SIM-A 10 (genesis 10)
  replay digest 63a6c3637de71781... live digest 63a6c3637de71781... (match)
```

The walkthrough drives the running service over HTTP (shortened):

```
 5. A buys 6 SIM-A at 105: fills 4 at the resting price 100, 2 lots rest
    PASS filled lots = 4
    PASS trade price (resting order sets the price) = 100
    PASS A cash available = 390
    PASS A cash reserved (2 lots x 105) = 210
 7. Retry the cancel with the same idempotency key (as after a lost response)
    PASS same receipt sequence = 4
    PASS A cash unchanged (no second release) = 600
 8. Refusals that must not change anything
    PASS same key with a different body is refused = 409
    PASS B cannot cancel A's order = 403
    PASS JSON number for a decimal field is refused (decimals travel as strings) = 400
10. Export the journal and audit it offline with the same independent checker
    PASS offline replay digest = 50066778eb035e8a...
11. Seeded lab workload: 2000 generated commands on lab-demo-mxrngkay
    accepted 1591, rejected 409, in 799 ms (2503 durable commands/s on this machine, not a benchmark)
WALKTHROUGH PASSED (11 steps)

== 3. Restart the service and check that every run came back from the journal
    recovered run demo-mxrngkay at seq 5 in 22 ms
    recovered run lab-demo-mxrngkay at seq 2001 in 214 ms
    PASS replay digest unchanged = 50066778eb035e8a...
WALKTHROUGH PASSED (3 steps)
```

## Command-line tool

`engine-core/target/tradeengine-core.jar` needs nothing but a JRE.

| Command | What it does |
| --- | --- |
| `demo` | The worked example above |
| `scenario --profile P --seed N --commands N [--journal FILE]` | Seeded synthetic run, audited; profiles `passive`, `crossing`, `cancel-heavy`, `mixed`, `burst`, `hotspot` |
| `oracle --seeds N --commands N` | Fast engine against the slow reference oracle |
| `audit FILE` | Independently verify an exported journal |
| `snapshot --commands N --every N` | Take, restore and replay from snapshots during a run |
| `market --commands N` | Rebuild public depth from batches and compare after every batch |
| `bundle --out FILE`, `verify-bundle FILE` | Write or check an evidence bundle |
| `bench --commands N [--rate R]` | In-memory latency percentiles (open loop with `--rate`) |

## Sample data

[`samples/`](samples/) holds a lab journal (801 batches, 3 instruments, 8 accounts), its evidence
bundle and HTML report, and the worked example's journal. Import a journal with
`POST /api/v1/runs/import` or audit it offline with `tradeengine-core.jar audit`.

## API

REST under `/api/v1`, a WebSocket at `/ws/market`, and Prometheus metrics at
`/actuator/prometheus`. Every amount travels as a decimal string. The full reference with the
WebSocket protocol is in [docs/api.md](docs/api.md); the runbook is in
[docs/operations.md](docs/operations.md).

## Tests

**329 tests**: 256 for the engine, 29 that start the real service and drive it over HTTP and
WebSocket, and 44 for the terminal. The beta this grew from had 44. Breakdown in
[docs/testing.md](docs/testing.md).

```bash
./mvnw -B verify                    # Java: engine, service, walkthrough
cd frontend && npm test             # terminal
```

CI ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs both, the end-to-end demo, the CLI
drills on the sample data, and a Docker build with a health probe.

## Performance

On one 4-vCPU development container the in-memory engine handles about 170,000 commands per
second with a p50 of 4.4 µs and a p99 of 22 µs. Through the service, where every command is its own
database transaction, one run commits about 2,400 commands per second cold and 5,000 to 7,500
warmed up on H2 (which does not sync every commit; PostgreSQL will be slower). Details and
method in [docs/benchmarks.md](docs/benchmarks.md). These are not benchmarks of anything real.

## Project layout

```
engine-core/        matching engine, journal, auditor, oracle, snapshots, read model, evidence, CLI
exchange-service/   Spring Boot service, WebSocket, outbox relay, snapshots, metrics (+ built terminal)
walkthrough/        scripted HTTP walkthrough and restart check
frontend/           React + TypeScript terminal (Vite, vitest)
samples/            synthetic journals, an evidence bundle and its report
scripts/            demo.sh and demo.ps1
deploy/             Prometheus config for compose
docs/               architecture, API, operations, testing, benchmarks, threat model, plan coverage
```

## Against the plan

This is version 1.0 of the *TradeEngine design plan*. Sixteen of its eighteen capabilities are done; the outbox feeds the read model and a file sink
instead of Kafka, and there are no JMH or k6 suites or signed releases. The table is in
[docs/plan-coverage.md](docs/plan-coverage.md).

## Honest notes

- The service binds to `127.0.0.1`, has no TLS and no login session. Keep it on your own machine.
  See [SECURITY.md](SECURITY.md) and [docs/threat-model.md](docs/threat-model.md).
- In H2 file mode the last moment of commits can be lost on a hard crash. The PostgreSQL profile is
  the durable path.
- Hashes and re-execution catch accidental corruption and forged balances. Someone with database
  write access could still write a different, internally consistent history.
- Recovery from a snapshot re-verifies the tail it replays. The audit endpoint always re-executes
  from genesis.

## License

MIT, see [LICENSE](LICENSE).

---

Part of [my software portfolio](https://ariovistas.github.io): projects across AI, security, cloud, DevOps, backend and web.
