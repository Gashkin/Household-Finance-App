import { useEffect, useRef, useState, type FormEvent } from 'react';
import { contracts, type Decision, type Detail, type Price, type Terms } from '../api/contracts';

type Input = { from: string; to: string; transactionIds: string[]; uses: number | null; usageNote: string | null;
  horizonStart: string; horizonEnd: string; changeDate: string | null; alternative: Price | null;
  alternativeFrequency: string | null; fee: Price | null; assumption: string | null };
type Money = { amount: string; currency: string };
type Row = { id: string; accountId: string; account: string; date: string; description: string; spend: string };
type View = { revision: number; input: Input | null; eligible: Row[]; selectedCount: number | null; charges: number | null;
  refunds: number | null; actual: Money | null; perUse: Money | null; annualRunRate: Money | null;
  scenarios: { choice: string; cost: Money | null; estimatedSaving: Money | null; reason: string }[];
  history: { termId: string; recordedOn: string | null; terms: Terms }[]; warnings: string[]; fingerprint: string | null };
const money = (value: Money | null) => value ? `${value.amount} ${value.currency}` : 'Unavailable';
const offset = (day: string, days: number) => new Date(Date.parse(day) + days * 86400000).toISOString().slice(0, 10);

export function SubscriptionCostValue({ detail, today, canEdit, changed }: {
  detail: Detail; today: string; canEdit: boolean; changed: () => void;
}) {
  const [input, setInput] = useState<Input>({ from: offset(today, -30), to: today, transactionIds: [], uses: null,
    usageNote: null, horizonStart: today, horizonEnd: offset(today, 90), changeDate: null,
    alternative: null, alternativeFrequency: 'MONTHLY', fee: null, assumption: null });
  const [view, setView] = useState<View | null>(null);
  const [revision, setRevision] = useState(detail.revision);
  const [rows, setRows] = useState<Row[]>([]);
  const [account, setAccount] = useState(''); const [search, setSearch] = useState('');
  const [choice, setChoice] = useState('KEEP'); const [decision, setDecision] = useState<Decision>('UNDECIDED');
  const [evidence, setEvidence] = useState(''); const [error, setError] = useState('');
  const [busy, setBusy] = useState(false); const generation = useRef(0);
  const [loaded, setLoaded] = useState(false);
  const root = '/' + detail.summary.id + '/analysis';
  useEffect(() => {
    let live = true;
    void contracts<View>(root).then(data => { if (live) {
      setView(data); setRows(data.eligible); setRevision(data.revision); if (data.input) setInput(data.input);
      setLoaded(true);
    } }).catch(err => { if (live) setError(err.message); });
    return () => { live = false; generation.current++; };
  }, [root]);
  function update(next: Input) {
    const periodChanged = next.from !== input.from || next.to !== input.to;
    if (periodChanged) { next = { ...next, uses: null, usageNote: null }; setRows([]); }
    generation.current++; setInput(next); setView(null); setError('');
  }
  async function calculate(event?: FormEvent) {
    event?.preventDefault(); if (busy) return;
    const ticket = ++generation.current; setBusy(true); setError('');
    try { const result = await contracts<View>(root + '/preview', { revision, input });
      if (ticket === generation.current) { setView(result); setRows(result.eligible); }
    } catch (err) { if (ticket === generation.current) setError((err as Error).message); }
    finally { setBusy(false); }
  }
  async function save(kind: 'analysis' | 'decision') {
    if (busy || !view?.fingerprint) return; setBusy(true); setError('');
    try {
      if (kind === 'analysis') { const result = await contracts<View>(root, { revision, input }, 'PUT'); setRevision(result.revision); setView(result); }
      else await contracts<Detail>(root + '/decision', { revision, input, fingerprint: view.fingerprint, decision, choice, evidence });
      changed();
    } catch (err) { setView(null); setError((err as Error).message); }
    finally { setBusy(false); }
  }
  const displayed = rows.filter(row => (!account || row.accountId === account) && row.description.toLowerCase().includes(search.toLowerCase()));
  const accountOptions = [...new Map(rows.map(row => [row.accountId, row.account])).entries()];
  const priceInput = (key: 'alternative' | 'fee', title: string) => <div className="contract-fields">
    <label>{title}<input inputMode="decimal" placeholder="Unknown" value={input[key]?.amount ?? ''} onChange={event => update({ ...input,
      [key]: event.target.value === '' ? null : { amount: event.target.value, currency: input[key]?.currency ?? 'EUR', effectiveFrom: key === 'alternative' ? input.changeDate : null } })} /></label>
    <label>{title} currency<input maxLength={3} value={input[key]?.currency ?? 'EUR'} disabled={!input[key]} onChange={event => update({ ...input,
      [key]: input[key] ? { ...input[key]!, currency: event.target.value.toUpperCase() } : null })} /></label>
  </div>;
  return <section aria-label="Subscription cost and value" className="bill-row subscription-analysis">
    <h3>Cost &amp; value</h3>
    <a href={'/api/contracts' + root + '/export'} download>Export saved cost and value analysis</a>
    <p>Actual recorded spend, recurring estimates and provider decisions answer different questions.</p>
    {error && <p role="alert">{error} Reload the saved contract if its revision changed.</p>}
    {view && <p>Current annualised recurring estimate: <strong>{money(view.annualRunRate)}</strong>.</p>}
    <p>Annualisation: weekly × 52, monthly × 12, quarterly × 4, yearly × 1. One-off prices have no recurring run-rate. Forecasts count scheduled charges instead.</p>
    {detail.summary.owned ? <>
      <form className="contract-form" onSubmit={calculate}><fieldset disabled={busy || !loaded || !canEdit}><legend>Evidence and comparison period</legend>
        <div className="contract-fields">
          <label>Recorded spend from<input type="date" required value={input.from} max={input.to} onChange={event => update({ ...input, from: event.target.value })} /></label>
          <label>Recorded spend through<input type="date" required value={input.to} min={input.from} max={today} onChange={event => update({ ...input, to: event.target.value })} /></label>
        </div>
        <p>Select charge and refund evidence explicitly. Positive activity is treated as a refund credit only when you select it for this subscription. These are booked, confirmed rows from your accounts. This selection does not assert complete coverage.</p>
        <div className="contract-fields">
          <label>Evidence account<select value={account} onChange={event => setAccount(event.target.value)}><option value="">All owned accounts</option>{accountOptions.map(([id, name]) => <option key={id} value={id}>{name}</option>)}</select></label>
          <label>Filter charge description<input value={search} onChange={event => setSearch(event.target.value)} /></label>
        </div>
        <div className="bill-actions">
          <button type="button" disabled={!displayed.length} onClick={() => update({ ...input, transactionIds: [...new Set([...input.transactionIds, ...displayed.map(row => row.id)])] })}>Select displayed evidence</button>
          <button type="button" onClick={() => update({ ...input, transactionIds: [] })}>Clear selection</button>
        </div>
        <p>{input.transactionIds.length} selected. Recalculate to refresh eligible rows after changing dates.</p>
        <ul className="contract-list">{displayed.map(row => <li key={row.id}><label>
          <input type="checkbox" checked={input.transactionIds.includes(row.id)} onChange={event => update({ ...input, transactionIds: event.target.checked ? [...input.transactionIds, row.id] : input.transactionIds.filter(id => id !== row.id) })} />
          {row.date} · {row.account} · {row.description} · {row.spend} EUR recorded spend
        </label></li>)}</ul>
        <div className="contract-fields">
          <label>Reported uses in this exact spend period<input type="number" min={0} max={1000000} step={1} value={input.uses ?? ''} onChange={event => update({ ...input, uses: event.target.value === '' ? null : Number(event.target.value) })} /></label>
          <label>Usage count source or note<textarea maxLength={500} value={input.usageNote ?? ''} onChange={event => update({ ...input, usageNote: event.target.value || null })} /></label>
        </div>
        <p>Usage is owner reported for the exact spend dates above. Zero uses gives no cost-per-use figure.</p>
        <div className="contract-fields">
          <label>Future comparison from<input type="date" required min={today} value={input.horizonStart} onChange={event => update({ ...input, horizonStart: event.target.value })} /></label>
          <label>Future comparison through<input type="date" required min={input.horizonStart} value={input.horizonEnd} onChange={event => update({ ...input, horizonEnd: event.target.value })} /></label>
          <label>Assumed change date<input type="date" min={input.horizonStart} max={input.horizonEnd} value={input.changeDate ?? ''} onChange={event => update({ ...input,
            changeDate: event.target.value || null, alternative: input.alternative ? { ...input.alternative, effectiveFrom: event.target.value || null } : null })} /></label>
        </div>
        {priceInput('alternative', 'Alternative price')}
        <label>Alternative billing frequency<select value={input.alternativeFrequency ?? 'MONTHLY'} onChange={event => update({ ...input, alternativeFrequency: event.target.value })}>{['WEEKLY', 'MONTHLY', 'QUARTERLY', 'YEARLY', 'ONE_OFF'].map(value => <option key={value}>{value}</option>)}</select></label>
        {priceInput('fee', 'Assumed exit or change fee')}
        <p>A blank fee means unknown; enter zero explicitly to assume no fee. Alternative billing starts on the change date. These are estimates.</p>
        <label>Scenario assumptions and sources<textarea maxLength={400} value={input.assumption ?? ''} onChange={event => update({ ...input, assumption: event.target.value || null })} /></label>
        <button type="submit">Recalculate cost and value</button>
      </fieldset></form>
      {view?.input && <>
        <p>Calculation snapshot for the displayed inputs. Recalculate after source changes; saving a decision rechecks them.</p>
        <ul>{view.warnings.map(warning => <li key={warning}>{warning}</li>)}</ul>
        <p>Recorded spend {view.input.from} through {view.input.to}: <strong>{money(view.actual)}</strong> · {view.charges} charges · {view.refunds} refunds.</p>
        <p>Recorded spend per reported use: <strong>{money(view.perUse)}</strong>. Selected-evidence coverage only.</p>
        <div className="analysis-table"><table><caption>Estimated choices: {view.input.horizonStart} through {view.input.horizonEnd}</caption><thead><tr><th>Choice</th><th>Estimated cost</th><th>Estimated saving vs keep</th><th>Basis or missing evidence</th></tr></thead>
          <tbody>{view.scenarios.map(s => <tr key={s.choice}><th>{s.choice}</th><td>{money(s.cost)}</td><td>{money(s.estimatedSaving)}</td><td>{s.reason}</td></tr>)}</tbody></table></div>
        {canEdit && <>
          <button type="button" disabled={busy} onClick={() => void save('analysis')}>Save analysis inputs</button>
          <fieldset disabled={busy || !detail.terms[detail.terms.length - 1]?.editable || !detail.terms[detail.terms.length - 1]?.term.terms.reviewEnabled}><legend>Explicit review decision</legend>
            <p>Renew means a same-provider plan change, Switch means a provider change, Cancel means intent. Provider action and confirmation stay separate. The choice and assumptions below are copied into lifecycle evidence visible to contract readers.</p>
            <label>Reviewed comparison<select value={choice} onChange={event => setChoice(event.target.value)}>{['KEEP', 'DOWNGRADE', 'CANCEL'].map(value => <option key={value}>{value}</option>)}</select></label>
            <label>Lifecycle decision<select value={decision} onChange={event => setDecision(event.target.value as Decision)}>{['UNDECIDED', 'KEEP', 'RENEW', 'SWITCH', 'CANCEL'].map(value => <option key={value}>{value}</option>)}</select></label>
            <label>Comparison decision notes<textarea maxLength={250} value={evidence} onChange={event => setEvidence(event.target.value)} /></label>
            <button type="button" onClick={() => void save('decision')}>Record reviewed comparison decision</button>
          </fieldset>
        </>}
      </>}
    </> : <p>Selected charges and dated usage are private to the subscription owner.</p>}
    {view && <details><summary>Price history and effective dates</summary><ul>{view.history.map((item, index) => <li key={index}>
      Term starts {item.terms.start}; {item.recordedOn ? `revision recorded ${item.recordedOn} (not a price-effective date)` : 'current saved terms'}.
      {' '}Standard {item.terms.standardPrice ? `${item.terms.standardPrice.amount} ${item.terms.standardPrice.currency}, effective ${item.terms.standardPrice.effectiveFrom ?? 'unknown'}` : 'unknown'};
      {' '}introductory {item.terms.promotionalPrice ? `${item.terms.promotionalPrice.amount} ${item.terms.promotionalPrice.currency}, effective ${item.terms.promotionalPrice.effectiveFrom ?? 'unknown'}` : 'none recorded'}.
      {' '}Source: {item.terms.reviewSource ?? 'not recorded'}.
    </li>)}</ul></details>}
  </section>;
}
