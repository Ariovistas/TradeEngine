# Benchmarks

These are **engine-only, in-memory** numbers from one development container (4 vCPU, OpenJDK 21).
They show the shape of the cost, not a promise. Run them yourself:

```bash
java -jar engine-core/target/tradeengine-core.jar bench --commands 200000 --profile mixed --seed 1
java -jar engine-core/target/tradeengine-core.jar bench --commands 100000 --profile burst --seed 1 --rate 50000
```

| Run | Throughput | p50 | p95 | p99 | p99.9 |
| --- | --- | --- | --- | --- | --- |
| Closed loop, `mixed`, 200k commands | about 172,000 commands/s | 4.4 µs | 12.0 µs | 22.4 µs | 120 µs |
| Open loop at 50,000/s, `burst`, 100k commands | 50,000 commands/s | 6.2 µs | 22.3 µs | 9.7 ms | 21 ms |

The open-loop run measures latency from each command's *scheduled* time, so pauses (GC, the
container's scheduler) show up in the tail instead of being hidden by coordinated omission.

## Durable path

Through the service every command is its own database transaction (lock the run row, insert the
command, receipt, batch and outbox row, commit). On the same container with the H2 file database,
one run committed about **2,400 commands per second** for a cold 2,000-command scenario and
**5,000 to 7,500 per second** once the JVM had warmed up (`POST /runs/{run}/scenarios`, profile
`mixed`). H2 in file mode does not force every commit to disk, so expect PostgreSQL with full
durability to be slower. Runs are independent, so separate runs commit in parallel.

## Other checks that double as load

- `oracle --seeds 20 --commands 400` compares about 16,000 trades event by event with the slow
  `BigInteger` reference matcher.
- `snapshot --commands 2000 --every 250` restores every snapshot and replays the tail.
- `market --commands 2000` rebuilds public depth from batches after every single batch.

The plan also calls for JMH micro-benchmarks and k6 load tests. Those are not in this repository.
