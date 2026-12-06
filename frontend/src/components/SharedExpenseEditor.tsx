import { useState, type FormEvent } from 'react';
import { type ActionInput, type Division, type Expense, type Source, type Workspace } from '../api/sharedExpenses';
import { minorToInput, money, parseMoney } from '../domain/money';

type Draft = { rowId: string; key: string; person: string; label: string; amount: string };
const blank = (): Draft => ({ rowId: crypto.randomUUID(), key: crypto.randomUUID(), person: '', label: '', amount: '' });

export function sourceText(source: Source) {
  return [source.date, source.description, source.account, money(Math.abs(source.amountMinor))].join(' · ');
}

export default function SharedExpenseEditor({ workspace, expense, save, cancel }: {
  workspace: Workspace; expense?: Expense;
  save: (id: string, revision: number, input: ActionInput) => void; cancel: () => void;
}) {
  const [id] = useState(() => expense?.id ?? crypto.randomUUID());
  const [purchaseId, setPurchase] = useState('');
  const [title, setTitle] = useState(expense?.title ?? '');
  const [reason, setReason] = useState('');
  const [division, setDivision] = useState<Division>(expense?.division ?? 'EQUAL');
  const [drafts, setDrafts] = useState<Draft[]>(() => expense?.shares.map(share => ({
    rowId: share.key, key: share.key, person: share.memberId ?? 'external', label: share.label, amount: minorToInput(share.amountMinor),
  })) ?? [blank(), blank()]);
  const [error, setError] = useState('');
  const purchase = expense?.purchase ?? workspace.purchases.find(source => source.ref.id === purchaseId);
  const total = expense?.totalMinor ?? (purchase ? -purchase.amountMinor : null);
  const even = total == null ? null : Math.floor(total / drafts.length);
  const extra = total == null ? 0 : total % drafts.length;

  function update(key: string, change: Partial<Draft>) {
    setDrafts(rows => rows.map(row => row.key === key ? { ...row, ...change } : row));
  }
  function submit(event: FormEvent) {
    event.preventDefault();
    try {
      if (!purchase) throw new Error('Choose a reviewed purchase.');
      const shares = drafts.map(row => {
        if (!row.person) throw new Error('Choose a person for every share.');
        return { key: row.key, memberId: row.person === 'external' ? null : row.person,
          label: row.person === 'external' ? row.label : undefined,
          amountMinor: division === 'CUSTOM' ? parseMoney(row.amount, 'Share') : undefined };
      });
      setError('');
      save(id, expense?.revision ?? 0, { action: expense ? 'REVISE' : 'PROPOSE',
        title, division, shares, purchase: expense ? undefined : purchase.ref, note: expense ? reason : undefined });
    } catch (failure) { setError((failure as Error).message); }
  }
  return <form className="payroll-card" onSubmit={submit}>
    <h3>{expense ? 'Revise shares' : 'Propose a shared expense'}</h3>
    {error && <p role="alert">{error}</p>}
    <div className="payroll-grid">
      {!expense && <label>Reviewed purchase
        <select required value={purchaseId} onChange={event => setPurchase(event.target.value)}>
          <option value="">Select a purchase</option>
          {workspace.purchases.map(source => <option key={source.ref.id} value={source.ref.id}>{sourceText(source)}</option>)}
        </select>
      </label>}
      <label>Title shared with participants
        <input required maxLength={120} value={title} onChange={event => setTitle(event.target.value)} />
      </label>
      {expense && <label>Revision reason
        <input required maxLength={160} value={reason} onChange={event => setReason(event.target.value)} />
      </label>}
      <label>Split method
        <select value={division} onChange={event => setDivision(event.target.value as Division)}>
          <option value="EQUAL">Equal shares</option><option value="CUSTOM">Custom amounts</option>
        </select>
      </label>
    </div>
    {total != null && <p>Purchase total <strong>{money(total)}</strong></p>}
    {division === 'EQUAL' && <p>Any leftover cents go to participants in the order shown, one cent each.</p>}
    {drafts.map((row, i) => <fieldset className="payroll-section" key={row.rowId}>
      <legend>Participant {i + 1}</legend>
      <div className="payroll-grid">
        <label>Person
          <select required value={row.person} onChange={event => update(row.key, {
            person: event.target.value, key: crypto.randomUUID(), label: '',
          })}>
            <option value="">Choose a household member</option>
            {workspace.members.map(member => <option key={member.id} value={member.id}
              disabled={drafts.some(other => other.key !== row.key && other.person === member.id)}>{member.label}</option>)}
            {row.person && row.person !== 'external' && !workspace.members.some(member => member.id === row.person) &&
              <option value={row.person}>{row.label} (inactive)</option>}
            <option value="external">External participant</option>
          </select>
        </label>
        {row.person === 'external' && <label>External label
          <input required maxLength={80} value={row.label} onChange={event => update(row.key, { label: event.target.value })} />
        </label>}
        {division === 'CUSTOM' && <label>Share amount (€)
          <input required inputMode="decimal" value={row.amount} onChange={event => update(row.key, { amount: event.target.value })} />
        </label>}
        {division === 'EQUAL' && even != null && <p>Proposed share <strong>{money(even + (i < extra ? 1 : 0))}</strong></p>}
      </div>
      {drafts.length > 2 && <button type="button" onClick={() => setDrafts(rows => rows.filter(draft => draft.key !== row.key))}>
        Remove participant {i + 1}
      </button>}
    </fieldset>)}
    <div className="payroll-actions">
      <button type="button" disabled={drafts.length >= 20} onClick={() => setDrafts(rows => [...rows, blank()])}>Add participant</button>
      <button type="submit">{expense ? 'Save revised shares' : 'Save proposal'}</button>
      <button type="button" onClick={cancel}>Back to shared expenses</button>
    </div>
  </form>;
}
