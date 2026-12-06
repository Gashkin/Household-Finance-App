import { useEffect, useRef, useState, type FormEvent } from 'react';
import { SplitError, loadSharedExpenses, saveSharedExpense, type ActionInput,
  type Expense, type Settlement, type Share, type Workspace } from '../api/sharedExpenses';
import { money, parseMoney } from '../domain/money';
import SharedExpenseEditor, { sourceText } from './SharedExpenseEditor';

const responses = {
  PAYER: 'Payer’s share', PENDING: 'Proposed', ACCEPTED: 'Agreed', DISPUTED: 'Disputed', EXTERNAL: 'External share',
};
const actions = {
  PROPOSE: 'Proposal created', REVISE: 'Shares revised', ACCEPT: 'Share accepted', DISPUTE: 'Share disputed',
  SETTLE: 'Payment recorded', REVERSE: 'Payment reversed', CANCEL: 'Expense cancelled',
};
const evidence = { MANUAL: 'Manual evidence', TRANSFER: 'Linked transfer', RECEIPT: 'Reviewed receipt' };
type Mode = { kind: 'new' | 'revise' | 'cancel' } | { kind: 'settle'; share: Share } | { kind: 'reverse'; payment: Settlement };

function PaymentLine({ payment }: { payment: Settlement }) {
  return <>{money(payment.amountMinor)} · {payment.date}
    {payment.evidence && <> · {evidence[payment.evidence]}</>}
    {payment.source ? <> · {sourceText(payment.source)}</> : payment.note && <> · {payment.note}</>}
    {payment.reversed && <> · Reversed</>}
    {payment.stale && <> · Evidence unavailable</>}
  </>;
}

function RecordPayment({ share, workspace, save, back }: {
  share: Share; workspace: Workspace; save: (input: ActionInput) => void; back: () => void;
}) {
  const [sourceId, setSource] = useState('');
  const [amount, setAmount] = useState('');
  const [date, setDate] = useState('');
  const [note, setNote] = useState('');
  const [error, setError] = useState('');
  const source = workspace.payments.find(p => p.ref.id === sourceId);

  function submit(event: FormEvent) {
    event.preventDefault();
    try {
      const amountMinor = parseMoney(amount, 'Payment');
      setError('');
      save({ action: 'SETTLE', shareKey: share.key, amountMinor,
        ...(source ? { receipt: source.ref } : { date, note }) });
    } catch (failure) { setError((failure as Error).message); }
  }
  return <form className="payroll-card" onSubmit={submit}>
    <h3>Record payment from {share.label}</h3>
    {error && <p role="alert">{error}</p>}
    <p>Outstanding {share.outstandingMinor == null ? 'unavailable' : money(share.outstandingMinor)}</p>
    <div className="payroll-grid">
      <label>Payment evidence
        <select value={sourceId} onChange={event => setSource(event.target.value)}>
          <option value="">Manual evidence</option>
          {workspace.payments.map(p => <option key={p.ref.id} value={p.ref.id}>
            {p.kind === 'TRANSFER' ? 'Linked transfer' : 'Reviewed receipt'} · {sourceText(p)}
          </option>)}
        </select>
      </label>
      <label>Payment amount (€)<input required inputMode="decimal" value={amount} onChange={event => setAmount(event.target.value)} /></label>
      {!source && <>
        <label>Payment date<input required type="date" value={date} onChange={event => setDate(event.target.value)} /></label>
        <label>Evidence note<input required maxLength={160} value={note} onChange={event => setNote(event.target.value)} /></label>
      </>}
    </div>
    <p>{source ? 'Matching reserves this whole receipt for this payment. The ledger entry keeps its existing classification.'
      : 'Use a short reference to the payment you received. This changes the shared balance only.'}</p>
    <div className="payroll-actions"><button type="submit">Save payment</button><button type="button" onClick={back}>Back to expense</button></div>
  </form>;
}

function CorrectExpense({ reversing, save, back }: {
  reversing: boolean; save: (note: string) => void; back: () => void;
}) {
  const [note, setNote] = useState('');
  const label = reversing ? 'Reverse payment' : 'Cancel shared expense';
  return <form className="payroll-card" onSubmit={event => { event.preventDefault(); save(note); }}>
    <h3>{label}</h3>
    <label>Reason<input required maxLength={160} value={note} onChange={event => setNote(event.target.value)} /></label>
    <div className="payroll-actions"><button type="submit">{label}</button><button type="button" onClick={back}>Back to expense</button></div>
  </form>;
}

function ExpenseDetail({ expense, edit, onAction, openMode }: {
  expense: Expense; edit: boolean; onAction: (input: ActionInput) => void; openMode: (mode: Mode) => void;
}) {
  const editable = expense.payer && edit && !expense.cancelled;
  const activePayments = expense.settlements.some(payment => !payment.reversed);
  return <article className="payroll-card" aria-label="Shared expense detail">
    <h3>{expense.title}</h3>
    <p>Paid by {expense.payerName} · {money(expense.totalMinor)}{expense.cancelled && ' · Cancelled'}</p>
    {expense.purchase && <p>Reviewed purchase · {sourceText(expense.purchase)}</p>}
    {expense.purchaseStale && <p role="alert">{expense.payer
      ? 'The purchase changed or is unavailable. Reverse any payments, cancel this proposal, and choose corrected reviewed evidence.'
      : 'The payer needs to review the purchase before the remaining amount can be confirmed.'}</p>}
    {expense.shares.map(share => <section key={share.key} className="payroll-section" aria-label={expense.payer ? share.label : 'Your share'}>
      <h4>{expense.payer ? share.label : 'Your share'}</h4>
      <dl className="payroll-facts">
        <div><dt>Share</dt><dd>{money(share.amountMinor)}</dd></div>
        <div><dt>Agreement</dt><dd>{responses[share.response]}</dd></div>
        {share.response !== 'PAYER' && <div>
          <dt>{share.response === 'ACCEPTED' || share.response === 'EXTERNAL' ? 'Outstanding' : 'Proposed balance'}</dt>
          <dd>{expense.cancelled ? 'Cancelled' : share.outstandingMinor == null ? 'Review evidence' : money(share.outstandingMinor)}</dd>
        </div>}
      </dl>
      {share.stale && !expense.purchaseStale && <p role="alert">{editable
        ? 'A receipt changed. Reverse the affected payment before recording it again.'
        : 'Payment evidence is being reviewed.'}</p>}
      {!expense.payer && !expense.cancelled && !expense.purchaseStale && <div className="payroll-actions">
        {share.response !== 'ACCEPTED' && <button onClick={() => onAction({ action: 'ACCEPT', shareKey: share.key })}>Accept share</button>}
        {share.response !== 'DISPUTED' && <button onClick={() => onAction({ action: 'DISPUTE', shareKey: share.key })}>Dispute share</button>}
      </div>}
      {editable && (share.outstandingMinor ?? 0) > 0 &&
        <button onClick={() => openMode({ kind: 'settle', share })}>Record payment from {share.label}</button>}
      {expense.settlements.some(payment => payment.shareKey === share.key) && <ul>
        {expense.settlements.filter(payment => payment.shareKey === share.key).map(payment => <li key={payment.id}>
          <PaymentLine payment={payment} />
          {editable && !payment.reversed && <>{' '}<button onClick={() => openMode({ kind: 'reverse', payment })}>Reverse payment</button></>}
        </li>)}
      </ul>}
    </section>)}
    <details><summary>Expense history</summary>
      <ol>{expense.history.map(entry => <li key={entry.revision}>
        {actions[entry.action]} · {new Date(entry.at).toLocaleString('en-IE')} · {entry.title}
        {entry.reason && <> · {entry.reason}</>}
        <ul>{entry.shares.map(share => <li key={share.key}>
          {expense.payer ? share.label : 'Your share'} · {money(share.amountMinor)} · {responses[share.response]}
        </li>)}</ul>
        {entry.settlement && <p><PaymentLine payment={entry.settlement} /></p>}
      </li>)}</ol>
    </details>
    {editable && <div className="payroll-actions">
      {!expense.purchaseStale && <button onClick={() => openMode({ kind: 'revise' })}>Revise shares</button>}
      <button disabled={activePayments} onClick={() => openMode({ kind: 'cancel' })}>Cancel shared expense</button>
      {activePayments && <small>Reverse active payments before cancelling.</small>}
    </div>}
  </article>;
}

export default function SharedExpensesWorkspace({ openReview }: { openReview: () => void }) {
  const [workspace, setWorkspace] = useState<Workspace | null>(null);
  const [selected, setSelected] = useState('');
  const [mode, setMode] = useState<Mode | null>(null);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const running = useRef(false);
  const retry = useRef<{ payload: string; id: string } | null>(null);
  const expense = workspace?.expenses.find(item => item.id === selected);

  function failed(failure: unknown) {
    setError(failure instanceof Error ? failure.message : 'Shared expenses could not be loaded.');
    if (failure instanceof SplitError && [401, 403, 404].includes(failure.status)) {
      setWorkspace(null); setSelected(''); setMode(null);
    }
  }

  useEffect(() => {
    let active = true;
    loadSharedExpenses().then(data => {
      if (active) { setWorkspace(data); setSelected(data.expenses[0]?.id ?? ''); }
    }).catch(failure => { if (active) failed(failure); });
    return () => { active = false; };
  }, []);

  async function run(action: () => Promise<void>) {
    if (running.current) return;
    running.current = true;
    setBusy(true); setError(''); setMessage('');
    try { await action(); } catch (failure) { failed(failure); }
    finally { running.current = false; setBusy(false); }
  }

  async function refresh(id: string) {
    const data = await loadSharedExpenses();
    setWorkspace(data);
    setSelected(data.expenses.some(item => item.id === id) ? id : data.expenses[0]?.id ?? '');
    setMode(null);
  }

  function save(id: string, revision: number, input: ActionInput) {
    void run(async () => {
      const body = { id, revision, ...input };
      const payload = JSON.stringify(body);
      if (retry.current?.payload !== payload) retry.current = { payload, id: crypto.randomUUID() };
      await saveSharedExpense({ ...body, operationId: retry.current.id });
      await refresh(id);
      retry.current = null;
      setMessage(actions[input.action] + '.');
    });
  }

  const act = (input: ActionInput) => { if (expense) save(expense.id, expense.revision, input); };
  const back = () => { setError(''); setMode(null); };
  return <section className="payroll-workspace">
    <h2>Shared expenses</h2>
    {error && <p role="alert">{error}</p>}
    {message && <p role="status">{message}</p>}
    {!workspace && !error && <p>Loading shared expenses…</p>}
    <fieldset className="payroll-controls" disabled={busy} aria-label="Shared expense controls">
      <div className="payroll-toolbar">
        {workspace?.canPropose && !mode && workspace.purchases.length > 0 &&
          <button onClick={() => { setMessage(''); setMode({ kind: 'new' }); }}>New shared expense</button>}
        {(!mode || error) && <button onClick={() => void run(() => refresh(selected))}>
          {mode ? 'Discard edits and reload' : 'Refresh shared expenses'}
        </button>}
      </div>
      {workspace && !mode && <>
        {workspace.canPropose && !workspace.purchases.length && <p>Review an outgoing in your own account to start a new split.{' '}
          <button onClick={openReview}>Open Review &amp; reconcile</button></p>}
        {workspace.expenses.length ? <label>Choose shared expense
          <select value={selected} onChange={event => { setSelected(event.target.value); setMessage(''); }}>
            {workspace.expenses.map(item => <option key={item.id} value={item.id}>
              {item.title} · {money(item.totalMinor)}{item.cancelled ? ' · Cancelled' : ''}
            </option>)}
          </select>
        </label> : <p>No shared expenses yet.</p>}
        {expense && <ExpenseDetail expense={expense} edit={workspace.canPropose} onAction={act}
          openMode={next => { setError(''); setMessage(''); setMode(next); }} />}
      </>}
      {workspace && (mode?.kind === 'new' || mode?.kind === 'revise') &&
        <SharedExpenseEditor workspace={workspace} expense={mode.kind === 'revise' ? expense : undefined} save={save} cancel={back} />}
      {workspace && mode?.kind === 'settle' && <RecordPayment share={mode.share} workspace={workspace} save={act} back={back} />}
      {mode?.kind === 'reverse' && <CorrectExpense reversing back={back}
        save={note => act({ action: 'REVERSE', settlementId: mode.payment.id, note })} />}
      {mode?.kind === 'cancel' && <CorrectExpense reversing={false} back={back} save={note => act({ action: 'CANCEL', note })} />}
    </fieldset>
  </section>;
}
