// Wire types for the TradeEngine API. Every number arrives as a decimal string: the engine keeps
// integers in minor units and never sends floating point.

export interface Instrument { symbol: string; lotSize: string; maxLots: string; tickValueMinor: string }

export interface RunSummary {
  runId: string;
  status: 'DRAFT' | 'ACTIVE' | 'PAUSED' | 'CLOSED' | string;
  headSeq: string;
  lastHash: string;
  openOrders: string;
  trades: string;
  instruments: Instrument[];
  accounts: string;
  simulationOnly: boolean;
}

export interface Level { priceTicks: string; lots: string; orders: string }

export interface Trade {
  tradeId: string;
  seq: string;
  symbol: string;
  lots: string;
  priceTicks: string;
  aggressorSide: 'BUY' | 'SELL';
}

export interface MarketSnapshot {
  type: 'snapshot';
  runId: string;
  symbol: string;
  seq: string;
  status: string;
  bids: Level[];
  asks: Level[];
  trades: Trade[];
  headSeq?: string;
  lagSeq?: string;
  stale?: boolean;
}

export interface MarketDelta {
  type: 'delta';
  runId: string;
  symbol: string;
  fromSeq: string;
  toSeq: string;
  status: string;
  bids: Level[];
  asks: Level[];
  trades: Trade[];
}

export interface Portfolio {
  accountId: string;
  asOfSeq: string;
  cashAvailable: string;
  cashReserved: string;
  shares: Record<string, { available: string; reserved: string }>;
}

export interface Order {
  orderId: string;
  accountId: string;
  symbol: string;
  side: 'BUY' | 'SELL';
  limitTicks: string;
  originalLots: string;
  remainingLots: string;
  filledLots: string;
  terminatedLots: string;
  tif: 'GTC' | 'IOC';
  acceptanceSeq: string;
  status: string;
}

export interface Receipt {
  seq: string;
  outcome: 'ACCEPTED' | 'REJECTED' | string;
  command: string;
  hash: string;
  orderId?: string;
  filledLots?: string;
  fills?: { tradeId: string; lots: string; priceTicks: string }[];
  status?: string;
  reason?: string;
  message?: string;
}

export interface Explain {
  tradeId: string;
  seq: string;
  symbol: string;
  lots: string;
  priceTicks: string;
  aggressorSide: string;
  maker: { orderId: string; side: string; limitTicks: string; acceptedSeq: string };
  taker: { orderId: string; side: string; limitTicks: string; acceptedSeq: string; tif?: string };
  priceImprovementTicks: string;
  priceImprovementMinor: string;
  rule: string;
  explanation: string;
}

export interface AuditReport {
  ok: boolean;
  runId: string;
  headSeq: string;
  lastHash: string;
  commands: string;
  accepted: string;
  rejected: string;
  trades: string;
  totals: Record<string, string>;
  genesisTotals: Record<string, string>;
  replayDigest: string;
  liveDigest: string;
  liveMatchesReplay: boolean;
  findings: string[];
  checks: string[];
  outboxPending: string;
}

export interface JournalBatch {
  seq: string;
  hash: string;
  prevHash: string;
  outcome: string;
  command: Record<string, string>;
  events: string[];
  deltas: string;
}

export interface OpsRun {
  runId: string;
  status: string;
  headSeq: string;
  hold: string | null;
  outboxPending: string;
  projectionSeq: string;
  projectionLag: string;
  projectionQuarantine: string | null;
  latestSnapshotSeq: string;
  lastRecovery: Recovery | null;
}

export interface Recovery {
  fromSeq: string;
  replayed: string;
  snapshotSeq: string | null;
  skippedSnapshots: string[];
  hold: string | null;
  elapsedMs?: string;
  headSeq?: string;
}

export interface OpsOverview {
  simulationOnly: boolean;
  ready: boolean;
  runs: OpsRun[];
  relayPaused: boolean;
  outboxPendingTotal: string;
  wsSessions: string;
  uptimeSeconds: string;
  heapUsedMb: string;
  recentAudit: { at: string; actor: string; run_id: string; action: string; result: string }[];
}

export interface ScenarioProfile { name: string; description: string }

export interface EvidenceCheck {
  ok: boolean;
  runId: string | null;
  headSeq: string | null;
  replayDigest: string | null;
  files: string[];
  findings: string[];
}

export interface Whoami { runId: string; role: 'participant' | 'operator' | string; accountId?: string }
