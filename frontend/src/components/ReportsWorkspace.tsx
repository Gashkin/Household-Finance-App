import { useEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { euroText } from '../api/ledger';
import {
  downloadReport, previewReport, reportOptions, scopeLabel,
  type Category, type Dataset, type Filter, type Observed, type Options,
  type PeriodKind, type Preview, type Range, type Report, type Scope,
} from '../api/reports';

const dateRange = (range: Range) => `${range.from} to ${range.to}`;
const money = (minor: number | null) => minor == null ? 'Unavailable' : euroText(minor) + ' EUR';
const categoryName = (c: Category) => [c.category || c.group, c.subcategory].filter(Boolean).join(' / ');
const label = (value: string) => value.toLowerCase().replace(/_/g, ' ');

function Table({ name, headings, children }: { name: string; headings: string[]; children: ReactNode }) {
  return <div className="report-table" role="region" aria-label={name} tabIndex={0}>
    <table aria-label={name}>
      <thead><tr>{headings.map(heading => <th key={heading} scope="col">{heading}</th>)}</tr></thead>
      <tbody>{children}</tbody>
    </table>
  </div>;
}

function Notes({ items }: { items: string[] }) {
  return items.length > 0 ? <ul className="report-notes">{items.map((item, index) => <li key={index}>{item}</li>)}</ul> : null;
}

function Totals({ actuals }: { actuals: Observed }) {
  return <>
    <dl className="report-totals">
      <div><dt>Reviewed net spending</dt><dd>{money(actuals.spentMinor)}</dd></div>
      <div><dt>Reviewed income</dt><dd>{money(actuals.incomeMinor)}</dd></div>
      <div><dt>Unresolved activity</dt><dd>{actuals.range ? actuals.unresolved : 'Unavailable'}</dd></div>
    </dl>
    <p>{actuals.range ? `Actuals ${dateRange(actuals.range)} · ${actuals.accountCount} ${actuals.accountCount === 1 ? 'account' : 'accounts'} · ${actuals.rows} ${actuals.rows === 1 ? 'activity row' : 'activity rows'}`
      : 'Actuals unavailable for these dates.'}</p>
  </>;
}

const PAGE_SIZE = 50;

function ReportBody({ report: r, actions }: { report: Report; actions: ReactNode }) {
  const [category, setCategory] = useState('');
  const [state, setState] = useState('');
  const [page, setPage] = useState(0);
  const detail = useRef<HTMLHeadingElement>(null);
  const rows = r.activity.filter(a => (!category || a.categoryKey === category || a.allocations.some(line => line.categoryKey === category)) && (!state || a.state === state));
  const names = new Map<string, string>();
  r.activity.forEach(a => {
    if (a.categoryKey && a.categoryLabel) names.set(a.categoryKey, a.categoryLabel);
    a.allocations.forEach(line => names.set(line.categoryKey, line.categoryLabel));
  });
  const first = page * PAGE_SIZE;
  const visibleRows = rows.slice(first, first + PAGE_SIZE);
  const budget = r.budget.data;
  const commitments = r.commitments.data;
  const savings = r.savings.data;

  function drillDown(key: string) {
    setCategory(key);
    setState('');
    setPage(0);
    detail.current?.focus();
  }

  return <>
    <section className="report-panel" aria-label="Report preview">
      <h3>Report preview</h3>
      <p>{scopeLabel[r.scope]} · {dateRange(r.selected)} · {r.currency} · Report v{r.version} · As of {r.asOf}</p>
      <Totals actuals={r.actuals} />
      <Notes items={r.warnings} />
      {r.comparison && <details open>
        <summary>Previous period</summary>
        <p>{r.comparison.note}</p>
        {r.comparison.previous && <Totals actuals={r.comparison.previous} />}
        {r.comparison.spendingChangeMinor != null &&
          <p>Spending change {money(r.comparison.spendingChangeMinor)} · Income change {money(r.comparison.incomeChangeMinor)}</p>}
      </details>}
    </section>
    {actions}
    {r.categories.length > 0 && <section className="report-panel">
      <h3>Spending by category</h3>
      <Table name="Spending groups" headings={['Group', 'Net spending']}>
        {r.groups.map(g => <tr key={g.key}><td>{g.name}</td><td>{money(g.spendMinor)}</td></tr>)}
      </Table>
      <Table name="Category spending" headings={['Category', 'Subcategory', 'Net spending', 'Source']}>
        {r.categories.map(c => <tr key={c.key}><td>{c.category || c.group}</td>
          <td>{c.subcategory || '—'}</td><td>{money(c.spendMinor)}</td>
          <td><button type="button" onClick={() => drillDown(c.key)} aria-label={`View activity for ${categoryName(c)}`}>View activity</button></td></tr>)}
      </Table>
    </section>}
    <section className="report-panel">
      <h3 ref={detail} tabIndex={-1}>Source activity</h3>
      {r.activity.length ? <>
        <div className="report-controls">
          {names.size > 0 && <label>Category
            <select value={category} onChange={event => { setCategory(event.target.value); setPage(0); }}>
              <option value="">All categories</option>
              {Array.from(names, ([key, value]) => <option key={key} value={key}>{value}</option>)}
            </select>
          </label>}
          <label>Activity state
            <select value={state} onChange={event => { setState(event.target.value); setPage(0); }}>
              <option value="">All states</option>
              {['Confirmed', 'Pending', 'Provisional'].map(value => <option key={value}>{value}</option>)}
            </select>
          </label>
        </div>
        {rows.length ? <><Table name="Source transactions"
          headings={r.scope === 'OWNED' ? ['Date', 'Account', 'Activity and source', 'Amount', 'State', 'Category', 'Spending impact']
            : ['Date', 'Account', 'Amount', 'State']}>
          {visibleRows.map((a, index) => <tr key={a.id ?? first + index}><td>{a.date}</td><td>{a.account}</td>
            {r.scope === 'OWNED' && <td>{a.description}<small>{a.source}</small>{a.reference && <small>{a.reference}</small>}
              {a.originalReference && <small>Original reference {a.originalReference}</small>}</td>}
            <td>{money(a.amountMinor)}</td><td>{a.state}{a.issue && <small>{a.issue}</small>}</td>
            {r.scope === 'OWNED' && <><td>{a.categoryLabel ?? '—'}
              {a.allocations.map(line => <small key={line.categoryKey}>{line.categoryLabel} · {money(line.spendMinor)}</small>)}</td>
              <td>{a.spendMinor == null ? '—' : money(a.spendMinor)}</td></>}</tr>)}
        </Table>
        {rows.length > PAGE_SIZE && <div className="report-actions report-pagination">
          <button type="button" disabled={page === 0} onClick={() => setPage(page - 1)}>Previous rows</button>
          <span aria-live="polite">{first + 1}–{Math.min(first + PAGE_SIZE, rows.length)} of {rows.length}</span>
          <button type="button" disabled={first + PAGE_SIZE >= rows.length} onClick={() => setPage(page + 1)}>Next rows</button>
        </div>}
        </> : <p>No source activity matches these filters.</p>}
      </> : <p>No source activity is recorded for these dates and this scope.</p>}
    </section>
    <section className="report-panel">
      <h3>Budget variance</h3>
      {budget ? <>
        <p>Actuals through {budget.actualsThrough ?? 'unavailable'} · Budget revision {budget.revision} · Planned income {money(budget.plannedIncomeMinor)} · Allocated {money(budget.allocatedMinor)} ·
          Categorised actuals {money(budget.actualMinor)} · Unresolved rows {budget.unresolved}</p>
        <Table name="Budget variance" headings={['Category', 'Original', 'Revised', 'Rollover', 'Actuals', 'Variance vs original', 'Remaining']}>
          {budget.rows.map(b => <tr key={b.categoryId}><td>{b.name}</td><td>{money(b.originalMinor)}</td>
            <td>{money(b.allocatedMinor)}</td><td>{money(b.rolloverMinor)}</td><td>{money(b.actualMinor)}</td>
            <td>{money(b.varianceMinor)}</td><td>{money(b.remainingMinor)}</td></tr>)}
        </Table>
        <Notes items={budget.warnings} />
      </> : <p>{r.budget.message}</p>}
    </section>
    <section className="report-panel">
      <h3>Booked balances</h3>
      {r.actuals.range && <p>As of {r.actuals.range.to}. Debt liabilities appear as negative balances.</p>}
      {r.accounts.length ? <Table name="Booked balances" headings={['Account', 'Type', 'Balance', 'Pending debits', 'Last reconciliation', 'Provenance']}>
        {r.accounts.map(a => <tr key={a.id}><td>{a.name}</td><td>{label(a.kind)}</td><td>{money(a.balanceMinor)}</td>
          <td>{money(a.pendingDebitMinor)}</td><td>{a.reconciledThrough ?? 'Unavailable'}</td><td>{a.provenance}</td></tr>)}
      </Table> : <p>No account balances are available for this scope and period.</p>}
    </section>
    <section className="report-panel">
      <h3>Recurring commitments</h3>
      {commitments?.length ? <Table name="Recurring commitments" headings={['Name', 'Due', 'Paid', 'Direction', 'State', 'Scheduled or estimated', 'Matched amount']}>
        {commitments.map((c, i) => <tr key={i}><td>{c.name}<Notes items={c.warnings} /></td><td>{c.dueDate}</td>
          <td>{c.paymentDate ?? '—'}</td><td>{label(c.direction)}</td><td>{label(c.state)}</td>
          <td>{money(c.amountMinor)}<small>{label(c.certainty)} · {label(c.amountType)}</small></td>
          <td>{c.matchedMinor == null ? '—' : money(c.matchedMinor)}</td></tr>)}
      </Table> : <p>{r.commitments.message ?? 'No recurring occurrences are recorded for these dates.'}</p>}
    </section>
    <section className="report-panel">
      <h3>Savings reservations</h3>
      {savings ? <>
        <p>Current reservations {money(savings.reservedMinor)} as of {savings.asOf}</p>
        <Table name="Savings reservations" headings={['Goal', 'Target date', 'Reserved', 'Funding gap']}>
          {savings.goals.map((g, i) => <tr key={i}><td>{g.name}</td><td>{g.dueDate}</td>
            <td>{money(g.reservedMinor)}</td><td>{money(g.gapMinor)}</td></tr>)}
        </Table>
        <Notes items={savings.warnings} />
      </> : <p>{r.savings.message}</p>}
    </section>
    <details className="report-panel"><summary>Calculation definitions</summary><Notes items={r.definitions} /></details>
  </>;
}

const downloads: [Dataset, string][] = [
  ['REPORT', 'Readable report'], ['ACCOUNTS', 'Accounts CSV'], ['ACTIVITY', 'Activity CSV'], ['ALLOCATIONS', 'Allocations CSV'],
  ['BUDGETS', 'Budgets CSV'], ['RECURRING', 'Recurring payments CSV'],
];

export default function ReportsWorkspace() {
  const [options, setOptions] = useState<Options | null>(null);
  const [filter, setFilter] = useState<Filter | null>(null);
  const [preview, setPreview] = useState<Preview | null>(null);
  const [busy, setBusy] = useState(true);
  const [exporting, setExporting] = useState(false);
  const [error, setError] = useState('');
  const [initialise, setInitialise] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    async function open() {
      setBusy(true);
      setError('');
      try {
        const next = await reportOptions(controller.signal);
        const initial: Filter = { scope: next.suggestedScope, kind: 'CALENDAR', month: next.today.slice(0, 7),
          from: next.today.slice(0, 8) + '01', to: next.today, budgetId: next.savedPeriods[0]?.id ?? '', compare: false };
        setOptions(next);
        setFilter(initial);
        setPreview(await previewReport(initial, controller.signal));
      } catch (failure) {
        if (!controller.signal.aborted) setError((failure as Error).message);
      } finally {
        if (!controller.signal.aborted) setBusy(false);
      }
    }
    void open();
    return () => controller.abort();
  }, [initialise]);

  function edit(changes: Partial<Filter>) {
    setFilter(current => current ? { ...current, ...changes } : null);
    setPreview(null);
    setError('');
  }

  async function run(event: FormEvent) {
    event.preventDefault();
    if (!filter) return;
    setPreview(null);
    setError('');
    setBusy(true);
    try { setPreview(await previewReport(filter)); }
    catch (failure) { setError((failure as Error).message); }
    finally { setBusy(false); }
  }

  async function download(dataset: Dataset) {
    if (!filter || !preview) return;
    setExporting(true);
    setError('');
    try { await downloadReport(filter, preview.fingerprint, dataset, preview.report.selected.from); }
    catch (failure) { setError((failure as Error).message); setPreview(null); }
    finally { setExporting(false); }
  }

  return <section className="reports-workspace">
    <h2>Reports</h2>
    <p>Review spending, budget variance and the records behind each period.</p>
    {filter && options && <form onSubmit={run} className="report-panel">
      <fieldset disabled={busy || exporting}>
        <legend>Report period and scope</legend>
        <div className="report-controls">
          <label>Scope<select value={filter.scope} onChange={event => {
            const scope = event.target.value as Scope;
            edit({ scope, kind: scope === 'SHARED' && filter.kind === 'SAVED' ? 'CALENDAR' : filter.kind });
          }}>
            <option value="OWNED">My records</option><option value="SHARED">Shared accounts</option>
          </select></label>
          <label>Period type<select value={filter.kind} onChange={event => edit({ kind: event.target.value as PeriodKind })}>
            <option value="CALENDAR">Calendar month</option><option value="CUSTOM">Custom dates</option>
            {filter.scope === 'OWNED' && options.savedPeriods.length > 0 && <option value="SAVED">Saved budget or pay period</option>}
          </select></label>
          {filter.kind === 'CALENDAR' && <label>Month<input type="month" required value={filter.month}
            onChange={event => edit({ month: event.target.value })} /></label>}
          {filter.kind === 'CUSTOM' && <>
            <label>From<input type="date" required value={filter.from} onChange={event => edit({ from: event.target.value })} /></label>
            <label>Through<input type="date" required value={filter.to} onChange={event => edit({ to: event.target.value })} /></label>
          </>}
          {filter.kind === 'SAVED' && <label>Saved period<select required value={filter.budgetId}
            onChange={event => edit({ budgetId: event.target.value })}>
            {options.savedPeriods.map(p => <option key={p.id} value={p.id}>{dateRange(p)}</option>)}
          </select></label>}
        </div>
        <label className="report-check"><input type="checkbox" checked={filter.compare}
          onChange={event => edit({ compare: event.target.checked })} /> Compare with previous period</label>
        <button type="submit" className="report-primary">Run report</button>
      </fieldset>
    </form>}
    {busy && <p role="status">Loading report…</p>}
    {error && <p role="alert">{error}</p>}
    {!options && !busy && <button type="button" onClick={() => setInitialise(value => value + 1)}>Retry</button>}
    {preview && <ReportBody key={preview.fingerprint} report={preview.report} actions={<section className="report-panel">
      <h3>Downloads</h3>
      <div className="report-actions">{downloads.filter(([kind]) => kind !== 'ALLOCATIONS' || preview.report.scope === 'OWNED').map(([kind, text]) => <button key={kind} type="button"
        disabled={exporting || (kind === 'BUDGETS' && !preview.report.budget.data)
          || (kind === 'RECURRING' && !preview.report.commitments.data)}
        onClick={() => void download(kind)}>{text}</button>)}</div>
    </section>} />}
  </section>;
}
