# Architecture

TradeEngine is a **simulated** exchange: synthetic instruments, synthetic accounts, simulated
matching. Nothing in it talks to a broker, exchange or market data feed.

## Components

```mermaid
flowchart LR
  subgraph Browser["Browser terminal (React + TypeScript)"]
    UI[Ladder, charts, ticket,<br/>portfolio, tape, operator tools]
  end
  subgraph Service["exchange-service (Spring Boot)"]
    API[REST /api/v1<br/>validation, tokens,<br/>rate limit, headers]
    RW[RunWriter<br/>one per run]
    REL[OutboxRelay]
    HUB[MarketHub<br/>MarketView per run]
    WS[/ws/market/]
    SNAP[SnapshotService]
    MET[Micrometer<br/>/actuator/prometheus]
  end
  subgraph Core["engine-core (plain Java, no dependencies)"]
    ENG[Engine<br/>books, reservations]
    JOUR[Batch + hash chain]
    AUD[Auditor<br/>BigInteger, re-execution]
    ORA[ReferenceMatcher<br/>oracle]
    GEN[ScenarioGenerator]
    EVB[EvidenceBundle + Report]
  end
  DB[(H2 file or<br/>PostgreSQL 16)]

  UI -- HTTPS-less local REST --> API
  UI <-- snapshot + deltas --> WS
  API --> RW --> ENG
  ENG --> JOUR
  RW -- one transaction:<br/>command, receipt,<br/>batch, outbox row --> DB
  RW -- kick --> REL
  REL -- batches in seq order --> HUB --> WS
  REL -. optional .-> FILE[(NDJSON file sink)]
  SNAP --> DB
  API --> AUD
  API --> EVB
  GEN --> RW
```

- **engine-core** holds every rule: price-time books, GTC and IOC, cancel, atomic replace, self-trade
  prevention, the run lifecycle, cash and share reservations in exact `long` minor units, and the
  sealed, hash-chained `Batch` that each command produces. It has no dependencies, so the auditor,
  the oracle and the CLI run anywhere a JRE does.
- **exchange-service** makes the engine durable. A `RunWriter` is the single writer for one run:
  it locks the run row, applies the command in memory, and writes the command, its receipt, the
  sealed batch and an outbox row in one database transaction. If anything around the commit fails
  it drops its memory and rebuilds from the journal before answering.
- **Read side.** The `OutboxRelay` delivers committed batches in sequence order to the `MarketHub`,
  which keeps a `MarketView` (public depth and tape) per run, built **only** from batches, never
  from engine memory. WebSocket clients get a snapshot and then one delta per batch. The relay can
  also append each batch to an NDJSON file, a stand-in for the plan's Kafka topic.
- **Snapshots** are taken every N batches. Recovery starts from the newest snapshot whose checksum,
  header and state digest verify, and replays only the tail. A corrupt snapshot is skipped, never
  trusted.

## The command path

```mermaid
sequenceDiagram
  participant C as Client
  participant A as API
  participant W as RunWriter
  participant E as Engine
  participant D as Database
  participant R as OutboxRelay
  participant H as MarketHub
  C->>A: POST /runs/{id}/orders (Idempotency-Key)
  A->>A: strict parse, token scope, rate limit
  A->>W: submit(command, key)
  W->>D: BEGIN; SELECT run FOR UPDATE; key seen?
  alt key already committed
    D-->>W: saved receipt
    W-->>C: same receipt ("replayed": true)
  else new key
    W->>E: apply(command)
    E-->>W: sealed batch (seq, prevHash, hash, events, deltas)
    W->>D: insert command, receipt, batch, outbox; COMMIT
    W-->>C: receipt
    W->>R: kick
    R->>D: pending outbox rows in seq order
    R->>H: publish(batch)
    H-->>C: WebSocket delta (fromSeq = cursor + 1)
  end
```

## Market data and resynchronisation

A client keeps a cursor. It starts from a snapshot at seq `S`, then applies a delta only when
`fromSeq == cursor + 1`. A delta at or below the cursor is a duplicate and ignored; anything past
`cursor + 1` is a gap, and the client sends `resync` to get a fresh snapshot. The same rule is
implemented twice, in `MarketDataClient` (Java, used by tests) and `frontend/src/lib/book.ts`
(used by the terminal), and both are tested against gaps, duplicates and foreign runs.

If the read model ever sees a batch whose `prevHash` does not match, it marks the projection
**quarantined**, stops applying, and the operator can rebuild it from the journal
(`POST /runs/{id}/projection/rebuild`).

## Recovery

```mermaid
flowchart TD
  S[Start or recovery drill] --> L[Load newest 3 snapshots]
  L --> V{checksum, header,<br/>state digest OK?}
  V -- no --> K[skip it, note why] --> L
  V -- yes --> R[restore engine at snapshot seq]
  V -- none left --> G[start from genesis]
  R --> T[replay journal tail, check every hash]
  G --> T
  T --> M{matches stored head?}
  M -- yes --> OK[run accepts commands]
  M -- no --> HOLD[run held for review]
```

Snapshot-based recovery re-verifies only the tail it replays. The independent audit
(`GET /runs/{id}/audit`) always re-executes the whole journal from genesis, so a full check is one
call away.

## Determinism

Given the same manifest and the same commands, the engine produces byte-identical batches. The
scenario generator uses SplitMix64, so a profile, seed and run id always yield the same command
trace; tests pin the trace hash of every profile. That is what lets the oracle, the auditor, the
snapshot drill and the evidence bundle all reach the same digests independently.
