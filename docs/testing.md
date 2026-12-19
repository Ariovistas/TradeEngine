# Tests

`./mvnw -B verify` runs **285 Java tests**; `cd frontend && npm test` runs **44 browser-terminal
tests**. The beta this grew from had 44 in total.

| Suite | Tests | What it proves |
| --- | --- | --- |
| `PropertyTest` | 121 | 60 seeded chaos traces (orders, cancels, replaces, pauses) agree with the reference oracle event by event, audit clean and replay to the same digest |
| `MarketViewTest` | 33 | The public read model, built from batches only, equals engine depth; duplicates, gaps, foreign runs and broken chains are caught and quarantined |
| `SnapshotTest` | 28 | Snapshots restore byte for byte; damaged body, header or digest is refused; recovery skips bad snapshots and replays the tail |
| `ScenarioGeneratorTest` | 13 | Every profile's trace hash is pinned; hotspot and burst shapes; bounds |
| `EngineTest` | 13 | The plan's worked example, priority, IOC, self-trade prevention, replace, lifecycle, rejections |
| `DifferentialTest` | 12 | Fast engine against the slow `BigInteger` reference matcher over every profile |
| `MarketDataClientTest` | 11 | Client sync rule: snapshot, contiguous deltas, duplicates, gaps, stale state |
| `EvidenceBundleTest` | 11 | Bundle is deterministic; every tampered file is caught |
| `AuditorTest` | 6 | Conservation, reservations and re-execution catch forged balances and histories |
| `ManifestTest`, `CanonJsonTest`, `HealthProbeTest` | 7 | Manifest validation, canonical JSON, container health probe |
| `ExhaustiveTraceTest` | 1 | All 6,561 four-command traces on a tiny book agree with the oracle |
| `ExchangeServiceTest` | 9 | The real service over HTTP: walkthrough, failpoints before and after commit, 16 concurrent retries of one key, restart, tampered journal, token scoping, malformed input |
| `ServiceOpsTest` | 19 | Snapshots and recovery drills (including a corrupt snapshot), outbox relay and lag, file sink order, WebSocket snapshot plus 80 deltas rebuilding the book, origin checks, trade explain, journal paging, evidence download and tamper detection, journal import (good, tampered, duplicate), token rotation and revocation, security headers, Prometheus metrics |
| `RateLimitTest` | 1 | Burst allowed, then `429` per token; reads not limited |
| `frontend` (vitest) | 44 | Book reducer and gap handling, WebSocket feed with backoff and resync, API client, every panel (ladder, charts, tape explain, ticket with idempotent retry, operator tabs), and the app falling back to polling |

## Also run by CI

- `scripts/demo.sh --no-wait`: builds nothing, uses the jars, runs the walkthrough, restarts the
  service and checks every run came back, imports the sample journal and verifies an evidence
  bundle downloaded from the service.
- CLI drills: `oracle`, `snapshot`, `market`, `verify-bundle`, `audit` on the files in `samples/`.
- `docker build` and a container health probe.

## Checked by hand for 1.0

The terminal was driven in a real Chromium (Qt WebEngine under Xvfb) to take the screenshots in
`docs/screenshots/`. That run found one bug the unit tests had missed (the app created a new API
client on every render, which made the WebSocket reconnect in a loop); it is fixed and has a
regression test.
