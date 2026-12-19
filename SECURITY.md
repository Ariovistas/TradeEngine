# Security

TradeEngine is a **local simulation**. It has no connection to any broker, exchange, bank, wallet
or market data feed, and it cannot place a real order. Instruments (`SIM-A`, `SIM-B`, `SIM-C`) and
accounts (`A`, `B`, `P01`..`P08`) are synthetic. Do not expose the service beyond your own machine.

## What it protects

- **Binding.** The service listens on `127.0.0.1` by default. The Docker image listens on all
  interfaces inside the container, and compose publishes it on `127.0.0.1` only.
- **Operator token.** Run creation, lifecycle, scenarios, audits, exports, evidence, import,
  snapshots, recovery, relay controls and token management need the operator token. Set
  `TRADEENGINE_ADMIN_TOKEN`, or the service writes a random one to `data/admin.token`
  (owner-only permissions where the file system allows).
- **Participant tokens.** One random token per account per run, shown once. Only its SHA-256 digest
  is stored. A token can trade and read only its own account in its own run. Tokens can be rotated
  or revoked by the operator, and both take effect at once.
- **Strict input.** Unknown fields, JSON numbers in decimal fields, signs, decimals, exponents and
  leading zeros are refused before the engine sees them. Imported journals are fully audited
  before anything is written.
- **Integrity.** Every command is journaled with a hash chain and re-executed on start; a run whose
  history does not reproduce is held. Snapshots carry checksums and digests and are skipped if
  damaged. Evidence bundles carry a checksum manifest and are re-audited on verification.
- **Browser.** `Content-Security-Policy` with `script-src 'self'`, `frame-ancestors 'none'`,
  `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, a
  restrictive `Permissions-Policy`, and `Cache-Control: no-store` on the API. The terminal keeps
  tokens in page memory only (no cookies, no local storage). The WebSocket checks the `Origin`.
- **Load.** Per-token token-bucket rate limit on writes (`429` with `Retry-After`), a cap on
  WebSocket sessions, and bounded send buffers that drop slow consumers.
- **Container.** Non-root user, read-only root file system in compose, all capabilities dropped,
  `no-new-privileges`.

## Known limits

- No TLS, no login session, no CSRF protection. Bearer tokens only.
- Someone with write access to the database can write a different but internally consistent
  history and re-hash it. Re-execution and conservation checks catch forged balances, not a
  different valid history. Signing the journal head would be a later step.
- In H2 file mode the last moment of commits can be lost on a hard crash. Use the PostgreSQL
  profile when durability matters.
- The passwords in `compose.yaml` and the tokens in tests and docs are local placeholder values,
  not secrets.

More detail in [docs/threat-model.md](docs/threat-model.md).

## Reporting

Please open an issue on the repository. This is a portfolio project with no production users, so
there is no private disclosure channel.
