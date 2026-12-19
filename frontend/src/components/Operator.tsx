import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { newKey, type Api } from '../lib/api';
import { shortHash } from '../lib/book';
import type { AuditReport, EvidenceCheck, JournalBatch, OpsOverview, Recovery, ScenarioProfile } from '../lib/types';

type Tab = 'runs' | 'lab' | 'audit' | 'journal' | 'ops';

interface Props { api: Api; runId: string | null; onRunsChanged: (select?: string) => void }

/**
 * Operator tools behind the operator token: create runs, drive the scenario lab, audit a run and
 * download its evidence bundle, read the journal and run the recovery drills. The token is kept in
 * memory for this tab only.
 */
export function Operator({ api, runId, onRunsChanged }: Props) {
  const [admin, setAdmin] = useState('');
  const [entered, setEntered] = useState('');
  const [tab, setTab] = useState<Tab>('runs');
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);

  const guard = async (fn: () => Promise<string | void>) => {
    setMessage(null);
    try {
      const text = await fn();
      if (text) setMessage({ ok: true, text });
    } catch (e) {
      setMessage({ ok: false, text: (e as Error).message });
    }
  };

  if (!admin) {
    return (
      <form className="row" onSubmit={(e) => { e.preventDefault(); setAdmin(entered.trim()); }}>
        <label>Operator token
          <input type="password" autoComplete="off" value={entered} onChange={(e) => setEntered(e.target.value)} />
        </label>
        <button type="submit" disabled={!entered.trim()}>Unlock operator tools</button>
        <p className="muted">The demo script prints a throwaway operator token. It stays in this tab only.</p>
      </form>
    );
  }

  const tabs: [Tab, string][] = [['runs', 'Runs'], ['lab', 'Scenario lab'], ['audit', 'Audit & evidence'],
    ['journal', 'Journal'], ['ops', 'Operations']];
  return (
    <div>
      <div role="tablist" className="tabs" aria-label="Operator tools">
        {tabs.map(([id, label]) => (
          <button key={id} role="tab" type="button" aria-selected={tab === id} onClick={() => setTab(id)}>{label}</button>
        ))}
        <button type="button" className="link right" onClick={() => { setAdmin(''); setEntered(''); }}>Lock</button>
      </div>
      {message && <p role={message.ok ? 'status' : 'alert'} className={message.ok ? 'ok' : 'error'}>{message.text}</p>}
      {tab === 'runs' && <Runs api={api} admin={admin} runId={runId} guard={guard} onRunsChanged={onRunsChanged} />}
      {tab === 'lab' && runId && <Lab api={api} admin={admin} runId={runId} guard={guard} />}
      {tab === 'audit' && runId && <Audit api={api} admin={admin} runId={runId} guard={guard} />}
      {tab === 'journal' && runId && <JournalView api={api} admin={admin} runId={runId} />}
      {tab === 'ops' && <Ops api={api} admin={admin} runId={runId} guard={guard} />}
      {!runId && tab !== 'runs' && tab !== 'ops' && <p className="muted">Create or pick a run first.</p>}
    </div>
  );
}

type Guard = (fn: () => Promise<string | void>) => Promise<void>;

function Runs({ api, admin, runId, guard, onRunsChanged }:
  { api: Api; admin: string; runId: string | null; guard: Guard; onRunsChanged: (s?: string) => void }) {
  const [fixture, setFixture] = useState<'demo' | 'lab'>('lab');
  const [name, setName] = useState('');
  const [tokens, setTokens] = useState<Record<string, string> | null>(null);
  const create = (e: FormEvent) => {
    e.preventDefault();
    void guard(async () => {
      const id = name.trim() || `${fixture}-${Date.now().toString(36)}`;
      const r = await api.createRun(admin, fixture, id);
      await api.lifecycle(admin, id, 'ACTIVATE', newKey('activate'));
      setTokens(r.participantTokens);
      onRunsChanged(id);
      return `Created and activated ${id}. Copy a participant token below; it is shown once.`;
    });
  };
  const life = (action: 'PAUSE' | 'RESUME' | 'CLOSE') => guard(async () => {
    if (!runId) return;
    const r = await api.lifecycle(admin, runId, action, newKey(action.toLowerCase()));
    onRunsChanged(runId);
    return `${action.toLowerCase()} ${r.outcome.toLowerCase()} at seq ${r.seq}${r.reason ? ` (${r.reason})` : ''}.`;
  });
  return (
    <div>
      <form className="row" onSubmit={create}>
        <label>Fixture
          <select value={fixture} onChange={(e) => setFixture(e.target.value as 'demo' | 'lab')}>
            <option value="lab">lab (3 instruments, 8 accounts)</option>
            <option value="demo">demo (1 instrument, 2 accounts)</option>
          </select>
        </label>
        <label>Run id <input value={name} onChange={(e) => setName(e.target.value)} placeholder="optional, lowercase" /></label>
        <button type="submit">Create run</button>
      </form>
      {tokens && (
        <table aria-label="Participant tokens">
          <thead><tr><th scope="col">Account</th><th scope="col">Participant token (shown once)</th></tr></thead>
          <tbody>{Object.entries(tokens).map(([a, t]) => <tr key={a}><td>{a}</td><td className="mono small">{t}</td></tr>)}</tbody>
        </table>
      )}
      {runId && (
        <div className="row">
          <span className="muted">Selected run {runId}:</span>
          <button type="button" onClick={() => life('PAUSE')}>Pause</button>
          <button type="button" onClick={() => life('RESUME')}>Resume</button>
          <button type="button" className="danger" onClick={() => life('CLOSE')}>Close run</button>
        </div>
      )}
    </div>
  );
}

function Lab({ api, admin, runId, guard }: { api: Api; admin: string; runId: string; guard: Guard }) {
  const [profiles, setProfiles] = useState<ScenarioProfile[]>([]);
  const [profile, setProfile] = useState('mixed');
  const [seed, setSeed] = useState('42');
  const [commands, setCommands] = useState('500');
  const [last, setLast] = useState<Record<string, string> | null>(null);
  useEffect(() => { api.profiles().then(setProfiles).catch(() => setProfiles([])); }, [api]);
  const run = (e: FormEvent) => {
    e.preventDefault();
    void guard(async () => {
      const r = await api.scenario(admin, runId, profile, seed, commands);
      setLast(r);
      return `Applied ${r.submitted} synthetic commands (${r.accepted} accepted, ${r.rejected} rejected); the run is now at seq ${r.headSeq}.`;
    });
  };
  return (
    <form onSubmit={run}>
      <p className="muted">Generate a seeded stream of synthetic orders and cancels. The same profile, seed and run give the same journal every time.</p>
      <div className="row">
        <label>Profile
          <select value={profile} onChange={(e) => setProfile(e.target.value)}>
            {profiles.map((p) => <option key={p.name} value={p.name}>{p.name}</option>)}
          </select>
        </label>
        <label>Seed <input inputMode="numeric" value={seed} onChange={(e) => setSeed(e.target.value)} /></label>
        <label>Commands <input inputMode="numeric" value={commands} onChange={(e) => setCommands(e.target.value)} /></label>
        <button type="submit">Run scenario</button>
      </div>
      <p className="muted">{profiles.find((p) => p.name === profile)?.description}</p>
      {last && <dl className="kv">{Object.entries(last).map(([k, v]) => <div key={k} className="kv-pair"><dt>{k}</dt><dd className="mono">{String(v)}</dd></div>)}</dl>}
    </form>
  );
}

function Audit({ api, admin, runId, guard }: { api: Api; admin: string; runId: string; guard: Guard }) {
  const [report, setReport] = useState<AuditReport | null>(null);
  const [check, setCheck] = useState<EvidenceCheck | null>(null);
  const audit = () => guard(async () => { setReport(await api.audit(admin, runId)); });
  const download = () => guard(async () => {
    const blob = await api.evidence(admin, runId);
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${runId}-evidence.zip`;
    a.click();
    URL.revokeObjectURL(url);
    return 'Evidence bundle downloaded.';
  });
  const verify = (file: File | undefined) => file && guard(async () => { setCheck(await api.verifyEvidence(admin, file)); });
  return (
    <div>
      <div className="row">
        <button type="button" onClick={audit}>Run independent audit</button>
        <button type="button" onClick={download}>Download evidence bundle</button>
        <label className="file">Verify a bundle <input type="file" accept=".zip,application/zip" onChange={(e) => verify(e.target.files?.[0])} /></label>
      </div>
      {report && (
        <div className={report.ok && report.liveMatchesReplay ? 'verdict ok' : 'verdict error'} role="status">
          <strong>{report.ok && report.liveMatchesReplay ? 'Audit passed' : 'Audit found problems'}</strong>
          {' '}for {report.commands} commands to seq {report.headSeq}: {report.accepted} accepted, {report.rejected} rejected, {report.trades} trades.
          <ul>{report.checks.map((c) => <li key={c}>✓ {c}</li>)}</ul>
          {report.findings.length > 0 && <ul>{report.findings.map((f) => <li key={f} className="error">{f}</li>)}</ul>}
          <table aria-label="Conservation">
            <thead><tr><th scope="col">Asset</th><th scope="col" className="num">At genesis</th><th scope="col" className="num">Now</th></tr></thead>
            <tbody>{Object.keys(report.totals).map((k) => (
              <tr key={k}><td>{k}</td><td className="num">{report.genesisTotals[k]}</td><td className="num">{report.totals[k]}</td></tr>
            ))}</tbody>
          </table>
          <p className="mono small">replay {shortHash(report.replayDigest, 16)} · live {shortHash(report.liveDigest, 16)}</p>
        </div>
      )}
      {check && (
        <div className={check.ok ? 'verdict ok' : 'verdict error'} role="status">
          <strong>{check.ok ? 'Bundle verified' : 'Bundle rejected'}</strong>
          {check.runId && <> · run {check.runId} to seq {check.headSeq}</>}
          {check.findings.length > 0 && <ul>{check.findings.map((f) => <li key={f}>{f}</li>)}</ul>}
        </div>
      )}
    </div>
  );
}

function JournalView({ api, admin, runId }: { api: Api; admin: string; runId: string }) {
  const [batches, setBatches] = useState<JournalBatch[]>([]);
  const [after, setAfter] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const load = useCallback(async (from: number) => {
    try {
      const j = await api.journal(admin, runId, from, 25);
      setBatches(j.batches);
      setAfter(from);
      setError(null);
    } catch (e) {
      setError((e as Error).message);
    }
  }, [api, admin, runId]);
  useEffect(() => { void load(0); }, [load]);
  return (
    <div>
      <div className="row">
        <button type="button" disabled={after === 0} onClick={() => load(Math.max(0, after - 25))}>Earlier</button>
        <span className="muted">Batches {after + 1} to {after + batches.length}</span>
        <button type="button" disabled={batches.length < 25} onClick={() => load(after + 25)}>Later</button>
      </div>
      {error && <p role="alert" className="error">{error}</p>}
      <ol className="timeline" aria-label="Journal">
        {batches.map((b) => (
          <li key={b.seq} className={b.outcome === 'ACCEPTED' ? '' : 'rejected'}>
            <span className="seq">#{b.seq}</span>
            <span className="cmd">{b.command.type}{b.command.side ? ` ${b.command.side}` : ''}{b.command.symbol ? ` ${b.command.symbol}` : ''}
              {b.command.limitTicks ? ` @${b.command.limitTicks}` : ''}{b.command.lots ? ` ×${b.command.lots}` : ''}{b.command.action ? ` ${b.command.action}` : ''}{b.command.orderId ? ` order ${b.command.orderId.slice(b.command.orderId.lastIndexOf(':') + 1)}` : ''}</span>
            <span className="muted small">{b.events.map((e) => e.split(' ')[0]).join(', ')}</span>
            <span className="mono small" title={b.hash}>{shortHash(b.prevHash, 8)} → {shortHash(b.hash, 8)}</span>
          </li>
        ))}
      </ol>
    </div>
  );
}

function Ops({ api, admin, runId, guard }: { api: Api; admin: string; runId: string | null; guard: Guard }) {
  const [o, setO] = useState<OpsOverview | null>(null);
  const [rec, setRec] = useState<Recovery | null>(null);
  const load = useCallback(() => api.overview(admin).then(setO).catch(() => setO(null)), [api, admin]);
  useEffect(() => {
    void load();
    const t = setInterval(load, 3000);
    return () => clearInterval(t);
  }, [load]);
  const act = (fn: () => Promise<string>) => guard(async () => { const t = await fn(); await load(); return t; });
  return (
    <div>
      <div className="row">
        <button type="button" onClick={() => act(async () => { await api.relay(admin, o?.relayPaused ? 'resume' : 'pause'); return o?.relayPaused ? 'Relay resumed.' : 'Relay paused: the read model will fall behind until you resume.'; })}>
          {o?.relayPaused ? 'Resume relay' : 'Pause relay'}
        </button>
        <button type="button" onClick={() => act(async () => { await api.relay(admin, 'drain'); return 'Outbox drained.'; })}>Drain outbox</button>
        {runId && <button type="button" onClick={() => act(async () => { const s = await api.snapshot(admin, runId); return `Snapshot at seq ${s.seq} (${s.bytes} bytes).`; })}>Take snapshot</button>}
        {runId && <button type="button" onClick={() => act(async () => { const r = await api.recover(admin, runId); setRec(r); return `Recovered from seq ${r.fromSeq}, replayed ${r.replayed} batches.`; })}>Recovery drill</button>}
      </div>
      {rec && <p className="muted">Last drill: started at {rec.snapshotSeq ? `snapshot seq ${rec.snapshotSeq}` : 'genesis'}, replayed {rec.replayed}{rec.skippedSnapshots.length ? `, skipped ${rec.skippedSnapshots.length} bad snapshot(s)` : ''}{rec.hold ? `, HOLD: ${rec.hold}` : ''}.</p>}
      {o && (
        <>
          <dl className="kv cols">
            <div className="kv-pair"><dt>Ready</dt><dd>{o.ready ? 'yes' : 'no'}</dd></div>
            <div className="kv-pair"><dt>Relay</dt><dd>{o.relayPaused ? 'paused' : 'running'}</dd></div>
            <div className="kv-pair"><dt>Outbox pending</dt><dd className="num">{o.outboxPendingTotal}</dd></div>
            <div className="kv-pair"><dt>Live sockets</dt><dd className="num">{o.wsSessions}</dd></div>
            <div className="kv-pair"><dt>Uptime</dt><dd className="num">{o.uptimeSeconds}s</dd></div>
            <div className="kv-pair"><dt>Heap</dt><dd className="num">{o.heapUsedMb} MB</dd></div>
          </dl>
          <table aria-label="Runs">
            <thead><tr><th scope="col">Run</th><th scope="col">Status</th><th scope="col" className="num">Head</th><th scope="col" className="num">Read model lag</th><th scope="col" className="num">Snapshot</th><th scope="col">Hold</th></tr></thead>
            <tbody>{o.runs.map((r) => (
              <tr key={r.runId}>
                <td>{r.runId}</td><td>{r.status}</td><td className="num">{r.headSeq}</td>
                <td className={Number(r.projectionLag) > 0 ? 'num warn' : 'num'}>{r.projectionLag}</td>
                <td className="num">{r.latestSnapshotSeq === '-1' ? '—' : r.latestSnapshotSeq}</td>
                <td className={r.hold ? 'error' : 'muted'}>{r.hold ?? 'none'}</td>
              </tr>
            ))}</tbody>
          </table>
          <h3>Recent operator actions</h3>
          <ul className="audit-log">{o.recentAudit.slice(0, 8).map((a, i) => (
            <li key={i}><span className="mono small">{a.at.replace('T', ' ').slice(0, 19)}</span> {a.actor} {a.action.toLowerCase().replace(/_/g, ' ')} {a.run_id} <span className="muted">{a.result}</span></li>
          ))}</ul>
        </>
      )}
    </div>
  );
}
