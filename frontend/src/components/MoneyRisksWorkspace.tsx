import { useEffect, useRef, useState, type FormEvent, type MouseEvent } from 'react';
import { useIdentity, type WorkspacePage } from '../api/access';
import { disableRiskEmails, loadRisks, RiskError, updateRisks, type RiskChange, type RiskInbox, type RiskItem } from '../api/risks';
import { dateInputOffset } from '../domain/dates';
import { minorToInput, money } from '../domain/money';

type Follow = (event: MouseEvent<HTMLAnchorElement>, page: WorkspacePage) => void;
type Save = (change: RiskChange, confirmation: string) => void;
type Filter = 'open' | 'quiet' | 'history';

const calendar = new Intl.DateTimeFormat('en-IE', { dateStyle: 'medium', timeZone: 'Europe/Dublin' });
const timestamp = new Intl.DateTimeFormat('en-IE', { dateStyle: 'medium', timeStyle: 'short', timeZone: 'Europe/Dublin' });

function day(date: string) {
  return <time dateTime={date}>{calendar.format(new Date(date))}</time>;
}

function riskOrder(a: RiskItem, b: RiskItem) {
  // Keep dated shortfalls and payments in view even with many unresolved records.
  return Number(a.risk.kind === 'EVIDENCE') - Number(b.risk.kind === 'EVIDENCE')
    || a.risk.date.localeCompare(b.risk.date);
}

function Settings({ inbox, save }: { inbox: RiskInbox; save: Save }) {
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget);
    save({
      path: 'settings',
      horizonDays: Number(fields.get('days')),
      bufferEuro: String(fields.get('buffer')),
    }, 'Settings saved. The inbox now uses the new horizon and buffer.');
  }

  return <details className="risk-option">
    <summary>Horizon and buffer</summary>
    <form key={inbox.horizonDays + '/' + inbox.bufferMinor} onSubmit={submit}>
      <label>Days ahead (1–90)
        <input name="days" required type="number" min="1" max="90" inputMode="numeric" defaultValue={inbox.horizonDays} />
      </label>
      <label>Buffer per account (€)
        <input name="buffer" required type="number" min="0" max="1000000" step="0.01" inputMode="decimal"
          defaultValue={minorToInput(inbox.bufferMinor)} />
      </label>
      <p>Each cash account has the same threshold. Changing it never moves money or changes a budget.</p>
      <button className="report-primary">Save risk settings</button>
    </form>
  </details>;
}

function RiskEmail({ email, save }: { email: NonNullable<RiskInbox['email']>; save: Save }) {
  const contracts = useIdentity()?.modules.flatMap(module => module.pages).find(page => page.id === 'contracts');
  return <details className="risk-option">
    <summary>Risk emails · {email.enabled ? 'On' : 'Off'}</summary>
    {email.status && <p>{email.status}</p>}
    {email.configured && <>
      <p>Get a generic reminder about open risks. Emails contain no account names, amounts or debt details.
        Your mail provider receives your address. The app needs to be running and online to send.</p>
      <p>Turning on risk emails is separate from contract reminders.</p>
      {email.verified && <p>Verified address <strong>{email.address}</strong></p>}
      {!email.verified && contracts && <p>
        <a href={contracts.path + '?view=email'}>Verify an email address</a> in Contracts &amp; subscriptions, then return here.
      </p>}
      {email.verified && email.address && !email.enabled &&
        <button onClick={() => save({ path: 'email', enabled: true, destination: email.address }, 'Risk emails enabled.')}>
          Enable risk emails
        </button>}
    </>}
    {email.enabled && <button onClick={() => save({ path: 'email', enabled: false }, 'Risk emails disabled.')}>
      Disable risk emails
    </button>}
  </details>;
}

function Decisions({ item, today, save }: { item: RiskItem; today: string; save: Save }) {
  const [snoozing, setSnoozing] = useState(false);
  const { id } = item;
  if (item.state !== 'OPEN') {
    return <button onClick={() => save({ path: 'decision', id, action: 'REOPEN' }, 'Risk reopened. See Open.')}>
      Reopen
    </button>;
  }
  const tomorrow = dateInputOffset(today, 1);
  function snooze(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const until = String(new FormData(event.currentTarget).get('until'));
    save({ path: 'decision', id, action: 'SNOOZE', until }, 'Snoozed until ' + calendar.format(new Date(until)) + '.');
  }
  return <>
    <button onClick={() => save({ path: 'decision', id, action: 'ACKNOWLEDGE' }, 'Acknowledged. The risk stays visible under Acknowledged & snoozed.')}>
      Acknowledge
    </button>
    <button aria-expanded={snoozing} onClick={() => setSnoozing(!snoozing)}>{snoozing ? 'Cancel snooze' : 'Snooze'}</button>
    {snoozing && <form className="report-actions" onSubmit={snooze}>
      <label>Snooze until
        <input name="until" type="date" required min={tomorrow} max={dateInputOffset(today, 90)} defaultValue={tomorrow} />
      </label>
      <button className="report-primary">Confirm snooze</button>
    </form>}
  </>;
}

function Warning({ item, today, follow, save }: { item: RiskItem; today: string; follow: Follow; save: Save }) {
  const identity = useIdentity();
  const { risk, state, until } = item;
  const pages = identity?.modules.flatMap(module => module.pages) ?? [];
  const sources = pages.filter(page => risk.links.includes(page.id));
  return <article className="report-panel risk-warning" data-kind={risk.kind}
    aria-label={risk.title + ' · ' + risk.account}>
    <div className="risk-row">
      <div>
        <p className="risk-meta">{day(risk.date)}
          {state === 'SNOOZED' && until && <> · Snoozed until {day(until)}</>}
          {state === 'ACKNOWLEDGED' && ' · Acknowledged'}
        </p>
        <h3>{risk.title}</h3>
        <p>{risk.account}</p>
      </div>
      {(risk.lowMinor !== null || risk.gapMinor !== null) && <dl className="risk-amounts">
        {risk.lowMinor !== null && <div><dt>Lowest cash</dt><dd>{money(risk.lowMinor)}</dd></div>}
        {risk.gapMinor !== null && <div><dt>Gap</dt><dd>{money(risk.gapMinor)}</dd></div>}
      </dl>}
    </div>
    <details>
      <summary>{risk.kind === 'EVIDENCE' ? 'Why this needs review' : 'Calculation and evidence'}</summary>
      <ul>{risk.details.map((line, index) => <li key={index}>{line}</li>)}</ul>
    </details>
    {identity?.canEdit && <div className="risk-row risk-actions">
      <div className="report-actions">
        {sources.map(page => <a key={page.id} href={page.path} onClick={event => follow(event, page)}>{page.label}</a>)}
      </div>
      <div className="report-actions"><Decisions item={item} today={today} save={save} /></div>
    </div>}
  </article>;
}

const kinds = { CASH: 'Cash shortfall', BUFFER: 'Below buffer', CARD: 'Card payment', EVIDENCE: 'Evidence review' };
function History({ events }: { events: RiskInbox['history'] }) {
  const [limit, setLimit] = useState(25);
  if (!events.length) return <p>No risk history yet.</p>;
  return <>
    <p className="risk-meta">Newest first, in Dublin time. History excludes account names and amounts.</p>
    <ol className="risk-events">
      {events.slice(0, limit).map((event, index) => <li key={index} className="risk-row">
        <div><strong>{event.event[0] + event.event.slice(1).toLowerCase()}</strong>
          {event.until && <> until {day(event.until)}</>} · {kinds[event.kind]} for {day(event.date)}</div>
        <time className="risk-meta" dateTime={event.at}>{timestamp.format(new Date(event.at))}</time>
      </li>)}
    </ol>
    {events.length > limit && <button onClick={() => setLimit(limit + 25)}>Show older activity</button>}
  </>;
}

type Failure = { text: string; denied?: boolean };

function failure(error: unknown, action: 'load' | 'save' | 'disable'): Failure {
  const status = error instanceof RiskError ? error.status : 0;
  if (status === 401 || status === 403) return {
    denied: true, text: 'Money risks are unavailable with your current access. Sign in again to check your permissions.',
  };
  if (action === 'disable') return { text: 'Could not confirm that risk emails are disabled. Try again or reload the inbox.' };
  if (status === 409) return { text: 'Money risks changed. Reload the inbox and check the latest details before deciding.' };
  if (action === 'save' && status === 400) return { text: 'Change rejected. Check your settings, date or verified address and try again.' };
  return { text: action === 'save' ? 'The change could not be confirmed. Reload to check what was saved before trying again.'
    : 'The risk inbox could not be loaded. Check your connection to the workspace and try again.' };
}

export default function MoneyRisksWorkspace({ follow }: { follow: Follow }) {
  const identity = useIdentity();
  const pages = identity?.modules.flatMap(module => module.pages) ?? [];
  const moneyPage = pages.find(page => page.id === 'money');
  const forecast = pages.find(page => page.id === 'forecast');
  const [inbox, setInbox] = useState<RiskInbox | null>(null);
  const [filter, setFilter] = useState<Filter>('open');
  const [refresh, setRefresh] = useState(0);
  const [saving, setSaving] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState<Failure | null>(null);
  const notice = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const controller = new AbortController();
    void loadRisks(controller.signal).then(result => {
      if (controller.signal.aborted) return;
      setInbox(result);
      if (refresh) setMessage('Money risks refreshed.');
    }).catch(err => {
      if (!controller.signal.aborted) setError(failure(err, 'load'));
    });
    return () => controller.abort();
  }, [refresh]);

  useEffect(() => {
    if (error || message) notice.current?.focus();
  }, [error, message]);

  function reload() {
    setError(null);
    setMessage('');
    setInbox(null);
    setFilter('open');
    setRefresh(count => count + 1);
  }

  async function optOut() {
    if (saving || inbox || !error || error.denied || !identity?.canEdit) return;
    setSaving(true);
    try {
      await disableRiskEmails();
      setError(null);
      setMessage('Risk emails disabled.');
    } catch (err) {
      setError(failure(err, 'disable'));
    } finally {
      setSaving(false);
    }
  }

  async function save(change: RiskChange, confirmation: string) {
    if (!inbox || saving || !identity?.canEdit) return;
    setSaving(true);
    setError(null);
    setMessage('');
    try {
      setInbox(await updateRisks(inbox.revision, change));
      if (change.path === 'settings') setFilter('open');
      setMessage(confirmation);
    } catch (err) {
      // Keep editable drafts only on a known validation rejection. Never display a stale or revoked snapshot.
      if (!(err instanceof RiskError && err.status === 400)) setInbox(null);
      setError(failure(err, 'save'));
    } finally {
      setSaving(false);
    }
  }

  const open = inbox?.items.filter(item => item.state === 'OPEN') ?? [];
  const quiet = inbox?.items.filter(item => item.state !== 'OPEN') ?? [];
  const visible = (filter === 'open' ? open : quiet).sort(riskOrder);
  return <section className="reports-workspace risk-workspace">
    <div className="risk-row">
      <h2>Money risks</h2>
      {inbox && !error && <button disabled={saving} onClick={reload}>Refresh risks</button>}
    </div>
    {(error || message) && <div tabIndex={-1} ref={notice} role={error ? 'alert' : 'status'}>
      {error?.text ?? message}
      {(error || !inbox) && <div className="report-actions">
        <button disabled={saving} onClick={reload}>Reload inbox</button>
        {error && !error.denied && !inbox && identity?.canEdit &&
          <button disabled={saving} onClick={optOut}>Disable risk emails</button>}
      </div>}
    </div>}
    {!error && !message && !inbox && <p role="status">Checking your accounts…</p>}
    {saving && <p role="status">Saving…</p>}
    {inbox && <>
      <p className="risk-meta">{day(inbox.today)} – {day(inbox.end)} · Dublin time · Your accounts only · {money(inbox.bufferMinor)} buffer per account</p>
      {!identity?.canEdit && <p>Read-only access. You can inspect your own risks. An editor role is needed to change settings, respond or correct the underlying records.</p>}
      {inbox.problem && <div className="risk-incomplete" role="alert">
        <strong>Incomplete outlook</strong>
        <p>{inbox.problem}</p>
        <p>Only independent checks are shown. Earlier forecasts remain unresolved.</p>
        {identity?.canEdit && forecast && <a href={forecast.path} onClick={event => follow(event, forecast)}>Check matches in Plan ahead</a>}
      </div>}
      <fieldset className="risk-layout" disabled={saving}>
        <aside aria-label="About money risks">
          {identity?.canEdit && <Settings inbox={inbox} save={save} />}
          {identity?.canEdit && inbox.email && <RiskEmail email={inbox.email} save={save} />}
          <details className="risk-option">
            <summary>How risks are checked</summary>
            <p>Only your own accounts count. Cash starts at the booked balance less pending debits. Credit limits never count as cash.</p>
            <p>Plan ahead reserves expenses before same-day income. Tomorrow’s projection includes unpaid amounts already due. Expected pay may arrive late.</p>
            <p>Card statements are reserved once. The minimum is a separate coverage check. A missed minimum can need review even when cash is sufficient.</p>
            <p>Acknowledging or snoozing only changes reminders. A change in amount, timing or evidence can reopen a risk.</p>
          </details>
        </aside>
        <div className="risk-results">
          <div className="report-actions" role="group" aria-label="Risk views">
            <button aria-pressed={filter === 'open'} onClick={() => setFilter('open')}>Open ({open.length})</button>
            <button aria-pressed={filter === 'quiet'} onClick={() => setFilter('quiet')}>Acknowledged &amp; snoozed ({quiet.length})</button>
            <button aria-pressed={filter === 'history'} onClick={() => setFilter('history')}>History</button>
          </div>
          {filter === 'history' ? <History events={inbox.history} /> : <>
            {filter === 'open' && !inbox.hasAccounts && <p>No accounts of your own to check.{' '}
              {identity?.canEdit && moneyPage && <a href={moneyPage.path} onClick={event => follow(event, moneyPage)}>Add an account in Money position</a>}
            </p>}
            {!visible.length && filter === 'quiet' && <p>No acknowledged or snoozed risks.</p>}
            {!visible.length && filter === 'open' && inbox.hasAccounts && !inbox.problem &&
              <p>{quiet.length ? 'No open risks. Check acknowledged and snoozed items for unresolved issues.'
                : 'No risks found in the available records for this period. Missing bills or late income can still change the outlook.'}</p>}
            {visible.map(item => <Warning key={item.id} item={item} today={inbox.today} follow={follow} save={save} />)}
          </>}
        </div>
      </fieldset>
    </>}
  </section>;
}
