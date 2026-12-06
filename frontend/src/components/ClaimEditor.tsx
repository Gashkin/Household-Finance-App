import { useRef, useState, type FormEvent } from 'react';
import { saveClaim, decisions, payerTypes, type Claim, type ClaimFields, type Source, type Workspace } from '../api/claims';
import { minorToInput, money, parseMoney } from '../domain/money';

export function sourceLabel(source: Source) {
  return [source.date, source.description, source.account, money(source.amountMinor)].join(' · ');
}

export default function ClaimEditor({ claim, workspace, save, run, cancel }: {
  claim?: Claim; workspace: Workspace; save: (id: string) => Promise<void>;
  run: (fn: () => Promise<void>) => Promise<void>; cancel: () => void;
}) {
  const [id] = useState(() => claim?.id ?? crypto.randomUUID());
  const [payer, setPayer] = useState(claim?.payer ?? '');
  const [payerType, setPayerType] = useState<ClaimFields['payerType']>(claim?.payerType ?? 'EMPLOYER');
  const [decision, setDecision] = useState<ClaimFields['decision']>(claim?.decision ?? 'DRAFT');
  const [submitted, setSubmitted] = useState(claim ? minorToInput(claim.submittedMinor) : '');
  const [approved, setApproved] = useState(claim?.approvedMinor == null ? '' : minorToInput(claim.approvedMinor));
  const [submittedDate, setSubmittedDate] = useState(claim?.submittedDate ?? '');
  const [expectedDate, setExpectedDate] = useState(claim?.expectedDate ?? '');
  const [manualSource, setManualSource] = useState(claim?.manualSource ?? '');
  const [plan, setPlan] = useState(claim?.planId ?? '');
  const [expenses, setExpenses] = useState<string[]>(claim?.expenses.map(ref => ref.id) ?? []);
  const [receipts, setReceipts] = useState<Record<string, string>>(() =>
    Object.fromEntries((claim?.receipts ?? []).map(ref => [ref.id, minorToInput(ref.amountMinor)])));
  const [filter, setFilter] = useState('');
  const [confirm, setConfirm] = useState(false);
  const retry = useRef({ payload: '', operationId: '' });
  const selectedExpense = new Set(expenses);
  const searched = filter.trim().toLocaleLowerCase();
  const matches = (source: Source) => sourceLabel(source).toLocaleLowerCase().includes(searched);
  const expenseOptions = workspace.sources.filter(s => s.amountMinor < 0 && (selectedExpense.has(s.id) || matches(s)));
  const receiptOptions = workspace.sources.filter(s => s.amountMinor > 0 && (s.id in receipts ||
    ((!s.originalId || selectedExpense.has(s.originalId)) && matches(s))));
  // Keep selected links visible while searching a long statement.
  const visibleExpenses = [...expenseOptions.filter(s => selectedExpense.has(s.id)),
    ...expenseOptions.filter(s => !selectedExpense.has(s.id)).slice(0, 30)];
  const visibleReceipts = [...receiptOptions.filter(s => s.id in receipts),
    ...receiptOptions.filter(s => !(s.id in receipts)).slice(0, 30)];
  const closed = decision === 'REJECTED' || decision === 'WITHDRAWN';
  const reviewApproval = decision === 'APPROVED' || (closed && approved !== '');
  function submit(e: FormEvent) {
    e.preventDefault();
    void run(async () => {
      const proposed: ClaimFields = {
        id, revision: claim?.revision ?? 0, payer: payer.trim(), payerType, decision,
        submittedMinor: parseMoney(submitted, 'Submitted amount'),
        approvedMinor: reviewApproval ? parseMoney(approved, 'Approved amount') : null,
        submittedDate: submittedDate || null, expectedDate: expectedDate || null,
        manualSource: manualSource.trim() || null, planId: plan || null,
        expenses: workspace.sources.filter(s => selectedExpense.has(s.id)).map(({id, fingerprint}) => ({id, fingerprint})),
        receipts: workspace.sources.filter(s => s.id in receipts).map(({id, fingerprint}) =>
          ({id, fingerprint, amountMinor: parseMoney(receipts[id], 'Receipt allocation')})),
      };
      const payload = JSON.stringify(proposed);
      if (retry.current.payload !== payload) retry.current = { payload, operationId: crypto.randomUUID() };
      await saveClaim({ ...proposed, operationId: retry.current.operationId });
      await save(id);
    });
  }
  return <form className="payroll-card" onSubmit={submit}>
    <h3>{claim ? 'Edit claim' : 'New claim'}</h3>
    <div className="payroll-grid">
      <label>Payer<input required value={payer} maxLength={80} onChange={e => setPayer(e.target.value)}/></label>
      <label>Payer type<select value={payerType} onChange={e => setPayerType(e.target.value as typeof payerType)}>
        {Object.entries(payerTypes).map(([v, name]) => <option value={v} key={v}>{name}</option>)}</select></label>
      <label>Decision<select value={decision} onChange={e => setDecision(e.target.value as typeof decision)}>
        {Object.entries(decisions).map(([v, name]) => <option value={v} key={v}>{name}</option>)}</select></label>
      <label>Submitted amount (€)<input required inputMode="decimal" value={submitted} onChange={e => setSubmitted(e.target.value)}/></label>
      {reviewApproval && <label>Approved amount (€)<input required={decision === 'APPROVED'} inputMode="decimal" value={approved} onChange={e => setApproved(e.target.value)}/></label>}
      <label>Submission date<input type="date" required={decision !== 'DRAFT'} value={submittedDate} onChange={e => setSubmittedDate(e.target.value)}/></label>
      <label>Expected receipt date<input type="date" value={expectedDate} onChange={e => setExpectedDate(e.target.value)}/></label>
      <label>Financial plan for follow-up<select value={plan} onChange={e => setPlan(e.target.value)}>
        <option value="">No plan linked</option>
        {workspace.plans.map(p => <option key={p.id} value={p.id}>{p.title}</option>)}</select></label>
    </div>
    <h4>Expense evidence</h4>
    <p>Select the expenses covered by this claim or enter a short source reference. Leave out medical details.</p>
    <label>Manual source<input value={manualSource} maxLength={120} required={!expenses.length}
      placeholder="e.g. Employer expense form 42" onChange={e => setManualSource(e.target.value)}/></label>
    <label>Find reviewed activity<input type="search" value={filter} onChange={e => setFilter(e.target.value)}/></label>
    <fieldset><legend>Reviewed expenses</legend>
      {!expenseOptions.length && <p>No matching reviewed expenses.</p>}
      {visibleExpenses.length < expenseOptions.length && <p>Showing {visibleExpenses.length} of {expenseOptions.length} expenses. Refine the activity search to see others.</p>}
      {visibleExpenses.map(s => <label key={s.id} className="payroll-check"><input type="checkbox" checked={selectedExpense.has(s.id)}
        onChange={e => setExpenses(e.target.checked ? [...expenses, s.id] : expenses.filter(id => id !== s.id))}/>{sourceLabel(s)}</label>)}
    </fieldset>
    <fieldset><legend>Match reviewed receipts</legend>
      <p>Enter the part of each bank receipt that settles this claim. Clear a selection to unlink it.</p>
      {!receiptOptions.length && <p>No matching reviewed receipts.</p>}
      {visibleReceipts.length < receiptOptions.length && <p>Showing {visibleReceipts.length} of {receiptOptions.length} receipts. Refine the activity search to see others.</p>}
      {visibleReceipts.map(s => <div key={s.id}>
        <label className="payroll-check"><input type="checkbox" checked={s.id in receipts}
          disabled={(closed || decision === 'DRAFT') && !(s.id in receipts)} onChange={e => {
            const next = { ...receipts };
            if (e.target.checked) next[s.id] = ''; else delete next[s.id];
            setReceipts(next);
          }}/>{sourceLabel(s)}</label>
        {s.id in receipts && <label>Allocate from {s.description} (€)<input required inputMode="decimal" value={receipts[s.id]}
          onChange={e => setReceipts({ ...receipts, [s.id]: e.target.value })}/></label>}
      </div>)}
    </fieldset>
    {claim?.stale && <label className="payroll-check"><input type="checkbox" required checked={confirm}
      onChange={e => setConfirm(e.target.checked)}/>Replace the previous evidence with the selections shown. Unavailable links will be removed.</label>}
    <div className="payroll-actions"><button type="submit">Save claim</button>
      <button type="button" onClick={cancel}>Cancel</button></div>
  </form>;
}
