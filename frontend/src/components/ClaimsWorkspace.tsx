import { useEffect, useRef, useState } from 'react';
import { ClaimError, decisions, loadClaims, payerTypes, settlements, type Claim, type Workspace } from '../api/claims';
import { money } from '../domain/money';
import ClaimEditor, { sourceLabel } from './ClaimEditor';

function evidenceAmount(minor: number | null) {
  return minor == null ? 'Review evidence' : money(minor);
}

function ClaimDetail({ claim, workspace, edit, openPlan }: {
  claim: Claim; workspace: Workspace; edit: () => void; openPlan: (id?: string) => void;
}) {
  const sources = new Map(workspace.sources.map(s => [s.id, s]));
  const plan = workspace.plans.find(p => p.id === claim.planId);
  return <article className="payroll-card" aria-label="Claim detail">
    <h3>{claim.payer}</h3>
    <p>{payerTypes[claim.payerType]} · {decisions[claim.decision]} · {settlements[claim.settlement]}</p>
    {claim.stale && <p role="alert">Linked evidence changed or is unavailable. Edit the claim to review its links. Its expectation is withheld.</p>}
    <dl className="payroll-facts">
      <div><dt>Submitted</dt><dd>{money(claim.submittedMinor)}</dd></div>
      <div><dt>Approved</dt><dd>{claim.approvedMinor == null ? 'No approval recorded' : money(claim.approvedMinor)}</dd></div>
      <div><dt>Disallowed</dt><dd>{evidenceAmount(claim.disallowedMinor)}</dd></div>
      <div><dt>Received</dt><dd>{evidenceAmount(claim.receivedMinor)}</dd></div>
      <div><dt>Outstanding</dt><dd>{evidenceAmount(claim.outstandingMinor)}</dd></div>
      <div><dt>Submission date</dt><dd>{claim.submittedDate ?? 'Unsubmitted'}</dd></div>
      <div><dt>Expected receipt date</dt><dd>{claim.expectedDate ?? 'Unscheduled'}</dd></div>
    </dl>
    <h4>Expense evidence</h4>
    {claim.manualSource && <p>Manual source · {claim.manualSource}</p>}
    <ul>{claim.expenses.map(ref => {
      const s = sources.get(ref.id);
      return s && <li key={ref.id}>{sourceLabel(s)}</li>;
    })}</ul>
    <h4>Matched receipts</h4>
    {!claim.receipts.length && <p>{claim.stale ? 'Receipt matches require review.' : 'No current receipt matches.'}</p>}
    <ul>{claim.receipts.map(ref => {
      const s = sources.get(ref.id);
      return s && <li key={ref.id}>{sourceLabel(s)} · Allocated {money(ref.amountMinor)}</li>;
    })}</ul>
    <h4>Follow-up</h4>
    {plan ? <button onClick={() => openPlan(plan.id)}>Open financial plan · {plan.title}</button> :
      <><p>Link a financial plan when editing this claim to track follow-up actions.</p>
        <button onClick={() => openPlan()}>Open Financial Plans to create a plan</button></>}
    <details><summary>Claim history ({claim.history.length})</summary>
      <ol>{claim.history.map(h => <li key={h.revision}>Revision {h.revision} · {new Date(h.recordedAt).toLocaleString('en-IE')} · {decisions[h.decision]}
        <p>Submitted {money(h.submittedMinor)} · Approved {h.approvedMinor == null ? 'unrecorded' : money(h.approvedMinor)}
          {' · '}Received {h.receivedMinor == null ? 'evidence unavailable' : money(h.receivedMinor)}
          {' · '}{h.expenseCount} expense links · {h.receiptCount} receipt links</p>
        <p>{payerTypes[h.payerType]} · {h.payer} · Submitted on {h.submittedDate ?? 'unrecorded date'}
          {' · '}Expected {h.expectedDate ?? 'date unknown'}
          {h.manualSource && <> · Manual source {h.manualSource}</>}
          {h.planId && <> · Follow-up {workspace.plans.find(p => p.id === h.planId)?.title}</>}</p>
        {h.expenses.map(ref => {
          const s = sources.get(ref.id);
          return s && <div key={s.id}>Expense · {sourceLabel(s)}</div>;
        })}
        {h.receipts.map(ref => {
          const s = sources.get(ref.id);
          return s && <div key={s.id}>Receipt · {sourceLabel(s)} · Allocated {money(ref.amountMinor)}</div>;
        })}
      </li>)}</ol>
    </details>
    <button onClick={edit}>Edit claim</button>
  </article>;
}

export default function ClaimsWorkspace({ initialId, openPlan }: { initialId: string | null; openPlan: (id?: string) => void }) {
  const [workspace, setWorkspace] = useState<Workspace | null>(null);
  const [selected, setSelected] = useState(initialId ?? '');
  const [mode, setMode] = useState<'list' | 'new' | 'edit'>('list');
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const claim = workspace?.claims.find(c => c.id === selected);
  function select(id: string) {
    setSelected(id);
    history.replaceState({ ...history.state, planId: id }, '');
  }
  function failed(e: unknown) {
    setError(e instanceof Error ? e.message : 'Unable to load claims.');
    if (e instanceof ClaimError && (e.status === 401 || e.status === 403)) {
      setWorkspace(null); setSelected(''); setMode('list');
    }
  }
  async function run(action: () => Promise<void>) {
    if (pending.current) return;
    pending.current = true; setBusy(true); setError(''); setMessage('');
    try { await action(); } catch (e) { failed(e); }
    finally { pending.current = false; setBusy(false); }
  }
  useEffect(() => {
    let active = true;
    loadClaims().then(data => {
      if (active) {
        setWorkspace(data);
        setSelected(data.claims.some(c => c.id === initialId) ? initialId! : data.claims[0]?.id ?? '');
      }
    }).catch(e => { if (active) failed(e); });
    return () => { active = false; };
  }, [initialId]);
  async function refresh(id: string) {
    const data = await loadClaims(); setWorkspace(data);
    select(data.claims.some(c => c.id === id) ? id : data.claims[0]?.id ?? '');
    setMode('list');
  }
  return <section className="payroll-workspace">
    <h2>Claims &amp; reimbursements</h2>
    {error && <p role="alert">{error}</p>}{message && <p role="status">{message}</p>}
    {!workspace && !error && <p>Loading claims…</p>}
    <fieldset className="payroll-controls" disabled={busy} aria-label="Claim controls">
      {(mode === 'list' || error) && <div className="payroll-toolbar">
        {mode === 'list' && workspace && <button onClick={() => { setError(''); setMessage(''); setMode('new'); }}>New claim</button>}
        <button onClick={() => void run(() => refresh(selected))}>{mode !== 'list' ? 'Discard edits and reload' : 'Refresh claims'}</button>
      </div>}
      {workspace && (mode === 'list' ? <>
        {!workspace.claims.length ? <p>No claims yet. Start with a reviewed expense or a manual reference.</p> :
          <label>Choose claim<select value={selected} onChange={e => { select(e.target.value); setMessage(''); }}>
            {workspace.claims.map(c => <option key={c.id} value={c.id}>{c.payer} · {c.submittedDate ?? 'Undated'} · Submitted {money(c.submittedMinor)} · {decisions[c.decision]} · {settlements[c.settlement]}</option>)}
          </select></label>}
        {claim && <ClaimDetail claim={claim} workspace={workspace} edit={() => { setError(''); setMessage(''); setMode('edit'); }}
          openPlan={id => { select(claim.id); openPlan(id); }}/>}
      </> : <ClaimEditor key={mode + selected} claim={mode === 'edit' ? claim : undefined} workspace={workspace}
        save={async id => { await refresh(id); setMessage('Claim saved.'); }} run={run}
        cancel={() => { setError(''); setMessage(''); setMode('list'); }}/>)}
    </fieldset>
  </section>;
}
