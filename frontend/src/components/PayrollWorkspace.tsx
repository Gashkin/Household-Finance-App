import { useEffect, useRef, useState } from 'react';
import { amountLabels, fields, frequencies, payroll, PayrollError,
  type Workspace, type Slip, type LocalTools } from '../api/payroll';
import { money } from '../domain/money';
import PayrollEditor from './PayrollEditor';
import PayrollPension from './PayrollPension';

const bankStates: Record<string, string> = {
  UNMATCHED: 'No bank receipt linked', INVALIDATED: 'The linked bank receipt is no longer eligible',
  CHANGED: 'Bank receipt changed since review', NET_UNKNOWN: 'Bank receipt linked; payslip net is unknown',
  MATCHED: 'Received amount matches net pay', VARIANCE: 'Bank receipt differs from net pay',
};
function observed(amount: number | null) { return amount == null ? 'Unknown' : money(amount); }

export default function PayrollWorkspace({ openPlan }: { openPlan: (id: string) => void }) {
  const [workspace, setWorkspace] = useState<Workspace | null>(null);
  const [tools, setTools] = useState<LocalTools | null>(null);
  const [selected, setSelected] = useState('');
  const [view, setView] = useState<'list' | 'new' | 'edit' | 'compare'>('list');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const [confirmDelete, setConfirmDelete] = useState(false);
  const pending = useRef(false);
  const mounted = useRef(false);
  const slip = workspace?.slips.find(s => s.id === selected);

  function fail(reason: unknown) {
    setError(reason instanceof Error ? reason.message : 'Unable to load payroll data.');
    if (reason instanceof PayrollError && [401, 403].includes(reason.status)) {
      setWorkspace(null); setSelected(''); setView('list');
    }
  }
  useEffect(() => {
    mounted.current = true;
    let active = true;
    payroll<Workspace>().then(value => {
      if (active) { setWorkspace(value); setSelected(value.slips[0]?.id ?? ''); }
    }).catch(e => { if (active) fail(e); });
    payroll<LocalTools>('/tools').then(value => { if (active) setTools(value); })
      .catch(() => { if (active) setTools(null); });
    return () => { active = false; mounted.current = false; };
  }, []);
  async function run(action: () => Promise<void>) {
    if (pending.current) return;
    pending.current = true;
    setBusy(true); setError(''); setMessage('');
    try { await action(); }
    catch (e) { if (mounted.current) fail(e); }
    finally { pending.current = false; if (mounted.current) setBusy(false); }
  }
  async function refresh() {
    const data = await payroll<Workspace>();
    setWorkspace(data);
    return data;
  }
  function show(next: typeof view) {
    setView(next); setConfirmDelete(false); setMessage(''); setError('');
  }
  const editing = view === 'new' || view === 'edit' && !!slip;
  return <section className="payroll-workspace">
    <h2>Pay &amp; pension</h2>
    {error && <p role="alert">{error}</p>}
    {message && <p role="status">{message}</p>}
    {!workspace ? <>{!error && <p>Loading payslips…</p>}{error && <button disabled={busy} onClick={() => void run(async () => {
      const data = await refresh(); setSelected(data.slips[0]?.id ?? '');
    })}>Retry payroll</button>}</> :
    <fieldset className="payroll-controls" disabled={busy} aria-label="Payroll controls">
      {!editing && <>
        <div className="payroll-toolbar">
          {workspace.slips.length > 0 && <label>Reviewed payslip<select value={selected} onChange={e => {
            setSelected(e.target.value); show('list');
          }}>{workspace.slips.map(s => <option key={s.id} value={s.id}>{s.date} · {s.job} · {s.reference}</option>)}</select></label>}
          <button onClick={() => show('new')}>Add payslip</button>
          <button onClick={() => void run(async () => {
            const data = await refresh();
            setSelected(data.slips.some(s => s.id === selected) ? selected : data.slips[0]?.id ?? '');
            setView('list'); setConfirmDelete(false); setMessage('Payslips and bank receipts refreshed.');
          })}>Refresh pay evidence</button>
        </div>
        {!workspace.slips.length && <p>No reviewed payslips yet. Add one manually or start with a local document.</p>}
      </>}
      {editing && <PayrollEditor key={view + selected + (slip?.revision ?? '')} slip={view === 'edit' ? slip : undefined}
        run={run} workspace={workspace} tools={tools} reopen={async () => {
          const latest = await refresh();
          if (!latest.slips.some(s => s.id === selected)) { setSelected(latest.slips[0]?.id ?? ''); show('list'); }
        }} cancel={() => show('list')}
        saved={async (job, date, reference) => {
          const data = await refresh();
          const item = data.slips.find(s => s.job === job && s.date === date && s.reference === reference);
          setSelected(item?.id ?? data.slips[0]?.id ?? ''); show('list'); setMessage('Reviewed payslip saved.');
        }} />}
      {!editing && slip && <article className="payroll-card">
        <h3>{slip.job} · {slip.reference}</h3>
        <p>{slip.date} · {frequencies[slip.frequency]} · {slip.regularRun ? 'Regular pay run' : 'Off-cycle pay run'} · {slip.layout}</p>
        <dl className="payroll-facts">{fields.map(key => <div key={key}><dt>{amountLabels[key]}</dt><dd>{observed(slip.amounts[key])}</dd></div>)}</dl>
        <p>Net less calculated cash pay: <strong>{observed(slip.arithmeticVarianceMinor)}</strong>. Cash pay includes regular gross, bonus and reimbursement, less other deductions and employee pension.</p>
        <h4>Bank reconciliation</h4>
        <p><strong>{bankStates[slip.bankState] ?? slip.bankState}</strong>{slip.receipt && <> · {slip.receipt.date} · {slip.receipt.description} · {money(slip.receipt.amountMinor)}</>}</p>
        {slip.varianceMinor != null && <p>Bank receipt less payslip net: {money(slip.varianceMinor)}</p>}
        <h4>Regular-pay baseline</h4>
        {slip.baselineDeltaMinor == null ? <p>No comparable baseline for this pay run.</p> :
          <p>Change from approved regular pay: <strong>{money(slip.baselineDeltaMinor)}</strong></p>}
        {slip.regularRun && slip.frequency !== 'OTHER' && slip.amounts.regularMinor != null && slip.baselineDeltaMinor !== 0 &&
          <button onClick={() => void run(async () => {
            await payroll('/slips/' + slip.id + '/baseline', 'PUT', { revision: slip.revision });
            await refresh(); setMessage('Regular-pay baseline approved.');
          })}>Approve regular-pay baseline</button>}
        {workspace.baselines.length > 0 && <details><summary>Baseline history</summary>
          <ul>{workspace.baselines.map(record => <li key={record.slipId + record.approvedAt}>
            {record.date} · {record.job} · {frequencies[record.frequency]} · {money(record.regularMinor)} · approved {new Date(record.approvedAt).toLocaleString('en-IE')}
          </li>)}</ul></details>}
        {slip.hasOriginal && <section>
          <h4>Retained original</h4>
          <div className="payroll-actions"><a href={'/api/payroll/slips/' + slip.id + '/original'} download>Download original</a>
            <button onClick={() => setConfirmDelete(true)}>Delete original</button></div>
          {confirmDelete && <div><p>Delete the original from this workspace? Earlier backups may still contain it.</p>
            <button onClick={() => void run(async () => {
              await payroll('/slips/' + slip.id + '/original?revision=' + slip.revision, 'DELETE');
              await refresh(); setConfirmDelete(false); setMessage('Original deleted from the workspace.');
            })}>Confirm original deletion</button> <button onClick={() => setConfirmDelete(false)}>Keep original</button></div>}
        </section>}
        <div className="payroll-actions"><button onClick={() => show('edit')}>Correct payslip or bank link</button>
          {view !== 'compare' && <button onClick={() => show('compare')}>Compare pension contribution</button>}</div>
      </article>}
      {!editing && slip && view === 'compare' && <PayrollPension key={slip.id + '-' + slip.revision} slip={slip} run={run} openPlan={openPlan} />}
      {!editing && workspace.slips.length > 0 && <ContributionTotals workspace={workspace} />}
    </fieldset>}
  </section>;
}

function ContributionTotals({ workspace }: { workspace: Workspace }) {
  const unknown = (key: keyof Slip['amounts']) => workspace.slips.filter(s => s.amounts[key] == null).length;
  return <section className="payroll-card">
    <h3>Pension contributions across reviewed payslips</h3>
    <dl className="payroll-facts">{([['Employee', workspace.employeeTotalMinor, unknown('employeeMinor')],
      ['Employer', workspace.employerTotalMinor, unknown('employerMinor')]] as const).map(([label, total, missing]) =>
      <div key={label}><dt>{label}</dt><dd>{missing === workspace.slips.length ? 'Unknown' : money(total)}</dd>
        {missing > 0 && <small>{missing} {missing === 1 ? 'payslip has' : 'payslips have'} no reviewed amount.</small>}</div>)}</dl>
    <p>These are contributions to the pension asset. Its current value depends on investment performance, fees and withdrawals.</p>
  </section>;
}
