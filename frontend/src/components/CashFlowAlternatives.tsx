import { useEffect, useRef, useState } from 'react';
import { forecast } from '../api/forecast';
import { useIdentity } from '../api/access';
import { money, parseMoney } from '../domain/money';

type Basis = 'OUTLOOK' | 'FORECAST';
type Action = 'FIXED' | 'RELATIVE' | 'ADD' | 'REPLACE' | 'MOVE' | 'CANCEL';
type Target = { id: string; kind: 'ACCOUNT' | 'EVENT'; label: string };
type Sources = { start: string; end: string; targets: Target[]; warnings: string[] };
type Assumption = {
  action: Action; target: string | null; amountMinor: number | null;
  date: string | null; label: string | null; direction: string | null;
};
type Item = { id: string; name: string; basis: Basis; revision: number };
type Summary = { closingMinor: number; lowestMinor: number; shortfallDate: string | null };
type SummaryPair = { baseline: Summary; scenario: Summary };
type Comparison = SummaryPair & { accounts: (SummaryPair & { id: string; name: string })[] };
type Detail = Item & { assumptions: Assumption[]; comparison: Comparison | null; warnings: string[] };

const labels: Record<Action, string> = {
  FIXED: 'Set opening position', RELATIVE: 'Adjust opening position by',
  ADD: 'Add expectation', REPLACE: 'Replace amount', MOVE: 'Move date', CANCEL: 'Cancel expectation',
};
const basisLabel: Record<Basis, string> = { FORECAST: 'Saved forecast plan', OUTLOOK: 'Account outlook' };
const path = '/alternatives';
function blank(basis: Basis): Detail {
  return { id: crypto.randomUUID(), name: '', basis, revision: 0, assumptions: [], warnings: [], comparison: null };
}

function AssumptionEditor({ basis, sources, onAdd }: {
  basis: Basis; sources: Sources; onAdd: (value: Assumption) => void;
}) {
  const [action, setAction] = useState<Action>('ADD');
  const [target, setTarget] = useState(''), [amount, setAmount] = useState('');
  const [date, setDate] = useState(''), [label, setLabel] = useState('');
  const [direction, setDirection] = useState('EXPENSE'), [error, setError] = useState('');
  const opening = action === 'FIXED' || action === 'RELATIVE';
  const adding = action === 'ADD';
  const needsTarget = !adding || basis === 'OUTLOOK';
  const accountTarget = opening || adding;
  const needsAmount = opening || adding || action === 'REPLACE';
  const needsDate = adding || action === 'MOVE';
  function append() {
    try {
      if (needsTarget && !target) throw Error('Choose a source first.');
      if (needsDate && (!date || date <= sources.start || date > sources.end)) {
        throw Error('Choose a date after the opening date and inside the comparison period.');
      }
      if (adding && !label.trim()) throw Error('Name the expectation.');
      let amountMinor = null;
      if (needsAmount) {
        const negative = opening && amount.startsWith('-');
        amountMinor = parseMoney(negative ? amount.slice(1) : amount, 'Amount') * (negative ? -1 : 1);
      }
      onAdd({ action, target: needsTarget ? target : null, amountMinor,
        date: needsDate ? date : null, label: adding ? label.trim() : null, direction: adding ? direction : null });
      setError(''); setTarget(''); setAmount(''); setDate(''); setLabel('');
    } catch (e) { setError((e as Error).message); }
  }
  return <fieldset><legend>Add an assumption</legend>
    <label>Change<select aria-label="Change" value={action} onChange={e => { setAction(e.target.value as Action); setTarget(''); setError(''); }}>
      {(Object.keys(labels) as Action[]).filter(a => basis === 'OUTLOOK' || (a !== 'FIXED' && a !== 'RELATIVE'))
        .map(a => <option value={a} key={a}>{labels[a]}</option>)}
    </select></label>
    {needsTarget && <label>{accountTarget ? 'Account' : 'Expectation'}<select aria-label={accountTarget ? 'Account' : 'Expectation'} value={target} onChange={e => setTarget(e.target.value)}>
      <option value="">Choose {accountTarget ? 'account' : 'expectation'}</option>
      {sources.targets.filter(t => t.kind === (accountTarget ? 'ACCOUNT' : 'EVENT'))
        .map(t => <option key={t.id} value={t.id}>{t.label}</option>)}
    </select></label>}
    {adding && <><label>Expectation name<input maxLength={100} value={label} onChange={e => setLabel(e.target.value)}/></label>
      <label>Direction<select aria-label="Direction" value={direction} onChange={e => setDirection(e.target.value)}>
        <option value="EXPENSE">Expense</option><option value="INCOME">Income</option></select></label></>}
    {needsAmount && <label>Amount in euros<input inputMode="decimal" value={amount} onChange={e => setAmount(e.target.value)}/></label>}
    {needsDate && <label>New date<input type="date" max={sources.end} value={date} onChange={e => setDate(e.target.value)}/></label>}
    {error && <p role="alert">{error}</p>}
    <button type="button" onClick={append}>Add to alternative</button>
  </fieldset>;
}

function Result({ value, label }: { value: SummaryPair; label: string }) {
  return <div className="bill-table"><table aria-label={label}><thead><tr><th>Measure</th><th>Baseline</th><th>Alternative</th></tr></thead>
    <tbody>{(['closingMinor', 'lowestMinor', 'shortfallDate'] as const).map((field, i) => <tr key={field}>
      <th>{['Closing position', 'Lowest position', 'First shortfall'][i]}</th>
      {[value.baseline, value.scenario].map((s, j) => <td key={j}>
        {field === 'shortfallDate' ? (s.shortfallDate ?? 'None in period') : money(s[field])}
      </td>)}</tr>)}</tbody></table></div>;
}

export default function CashFlowAlternatives() {
  const canEdit = useIdentity()?.canEdit === true;
  const [items, setItems] = useState<Item[]>([]), [draft, setDraft] = useState<Detail>(() => blank('OUTLOOK'));
  const [sources, setSources] = useState<Sources | null>(null), [sourceError, setSourceError] = useState('');
  const [busy, setBusy] = useState(false), [error, setError] = useState(''), [status, setStatus] = useState('');
  const [sourceEpoch, setSourceEpoch] = useState(0), [deleting, setDeleting] = useState(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    let active = true;
    forecast<Item[]>(path).then(value => { if (active) setItems(value); })
      .catch(e => { if (active) setError(e.message); });
    return () => { active = false; mounted.current = false; };
  }, []);
  useEffect(() => {
    let active = true;
    setSources(null); setSourceError('');
    forecast<Sources>(path + '/sources?basis=' + draft.basis).then(value => { if (active) setSources(value); })
      .catch(e => { if (active) setSourceError(e.message); });
    return () => { active = false; };
  }, [draft.basis, sourceEpoch]);
  async function run(action: () => Promise<void>) {
    setBusy(true); setError(''); setStatus(''); setDeleting(false);
    try { await action(); } catch (e) {
      if (mounted.current) {
        setError((e as Error).message);
        setDraft(current => ({ ...current, comparison: null, warnings: [] }));
        setSourceEpoch(value => value + 1);
      }
    } finally { if (mounted.current) setBusy(false); }
  }
  function change(patch: Partial<Detail>) {
    setDraft({ ...draft, ...patch, comparison: null, warnings: [] }); setStatus(''); setDeleting(false);
  }
  function reset() { setDraft(blank(draft.basis)); setDeleting(false); setError(''); setStatus(''); }
  async function open(id: string) {
    setDraft(blank(draft.basis)); setSources(null);
    const value = await forecast<Detail>(path + '/' + encodeURIComponent(id));
    setDraft(value); setSourceEpoch(n => n + 1);
  }
  async function save() {
    const { id, revision, name, basis, assumptions } = draft;
    const value = await forecast<Detail>(path, { id, revision, name: name.trim(), basis, assumptions });
    setDraft(value); setItems(list => [...list.filter(item => item.id !== value.id), value]);
    setSourceEpoch(n => n + 1); setStatus('Alternative saved.');
  }
  async function remove() {
    await forecast(path + '/' + encodeURIComponent(draft.id) + '/delete', { revision: draft.revision });
    setItems(list => list.filter(item => item.id !== draft.id)); reset(); setStatus('Alternative deleted.');
  }
  const warnings = [...new Set([...(sources?.warnings ?? []), ...draft.warnings])];
  const hasUnavailable = draft.assumptions.some(a => a.target === null && (a.action !== 'ADD' || draft.basis === 'OUTLOOK'));
  return <section className="cash-flow-alternatives" aria-label="Cash-flow alternatives"><h3>Cash-flow alternatives</h3>
    <fieldset disabled={busy}><legend>Your saved alternatives</legend>
      <label>Open an alternative<select aria-label="Open an alternative" value={draft.revision ? draft.id : ''} onChange={e => {
        if (e.target.value) void run(() => open(e.target.value)); else reset();
      }}><option value="">New alternative</option>{items.map(i => <option key={i.id} value={i.id}>{i.name} · {basisLabel[i.basis]}</option>)}</select></label>
      <button onClick={() => void run(async () => { setItems(await forecast<Item[]>(path));
        if (draft.revision) await open(draft.id); else setSourceEpoch(n => n + 1); })}>Reload saved alternatives</button>
      {draft.revision > 0 && <button onClick={reset}>New alternative</button>}
    </fieldset>
    {error && <p role="alert">{error}</p>}{status && <p role="status">{status}</p>}
    {!canEdit && <p>Your current role allows you to reopen saved alternatives.</p>}
    <fieldset disabled={busy || !canEdit}><legend>{draft.revision ? 'Saved alternative' : 'Create alternative'}</legend>
      <label>Alternative name<input maxLength={80} value={draft.name} onChange={e => change({ name: e.target.value })}/></label>
      <label>Comparison basis<select aria-label="Comparison basis" value={draft.basis} disabled={draft.revision > 0 || draft.assumptions.length > 0}
        onChange={e => { setSources(null); change({ basis: e.target.value as Basis }); }}>
        <option value="OUTLOOK">Account outlook</option><option value="FORECAST">Saved forecast plan</option></select></label>
      {sources && <p>Comparison period {sources.start} to {sources.end}</p>}
      {sourceError && <p role="alert">{sourceError}</p>}
      {sources && <AssumptionEditor key={draft.id + draft.basis + sourceEpoch} basis={draft.basis} sources={sources}
        onAdd={assumption => change({ assumptions: [...draft.assumptions, assumption] })}/>}
      {draft.assumptions.length > 0 && <ol aria-label="Scenario assumptions">{draft.assumptions.map((a, i) => {
        const target = sources?.targets.find(t => t.id === a.target);
        const description = [labels[a.action], target?.label ?? (a.target && !sources && !sourceError ? 'Loading source…'
            : (a.target || a.action !== 'ADD' || draft.basis === 'OUTLOOK') ? 'Unavailable source' : ''),
          a.label, a.direction, a.amountMinor == null ? '' : money(a.amountMinor), a.date].filter(Boolean).join(' · ');
        return <li key={i}>{description} <button aria-label={'Remove assumption ' + (i + 1)}
          onClick={() => change({ assumptions: draft.assumptions.filter((_, n) => n !== i) })}>Remove</button></li>;
      })}</ol>}
      {hasUnavailable && <p role="status">Remove every unavailable assumption before saving. You can also delete this alternative.</p>}
      <button disabled={!draft.name.trim() || hasUnavailable} onClick={() => void run(save)}>Save and compare</button>
      {draft.revision > 0 && (deleting ? <><button onClick={() => void run(remove)}>Confirm deletion</button>
        <button onClick={() => setDeleting(false)}>Keep alternative</button></>
        : <button onClick={() => setDeleting(true)}>Delete alternative</button>)}
    </fieldset>
    {warnings.map(w => <p key={w}>{w}</p>)}
    {draft.comparison && <section aria-label="Comparison results"><h4>Household comparison</h4>
      <Result value={draft.comparison} label="Cash-flow comparison"/>
      {draft.comparison.accounts?.map(a => <details key={a.id}><summary>{a.name}</summary>
        <Result value={a} label={a.name + ' comparison'}/></details>)}
    </section>}
  </section>;
}
