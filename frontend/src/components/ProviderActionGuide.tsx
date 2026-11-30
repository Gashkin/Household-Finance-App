import { useEffect, useRef, useState, type FormEvent } from 'react';
import { contracts, type Detail, type Decision, type TermView } from '../api/contracts';
import { label } from './ContractTerms';

type Route = { channel: string; label: string };
type Guide = { action: Decision; channel: string; label: string; url: string | null;
  instruction: string; checkedOn: string; reminders: string[] };

export function ProviderActionGuide({ detail, view, back, attempt, confirm }: {
  detail: Detail; view: TermView; back: () => void; attempt: () => void; confirm: () => void;
}) {
  const [routes, setRoutes] = useState<Route[] | null>(null);
  const [channel, setChannel] = useState('');
  const [acknowledged, setAcknowledged] = useState(false);
  const [guide, setGuide] = useState<Guide | null>(null);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const [retry, setRetry] = useState(0);
  const path = '/' + detail.summary.id + '/terms/' + view.term.id;
  const decision = view.term.decisions[view.term.decisions.length - 1]?.decision;

  useEffect(() => {
    let live = true;
    void contracts<Route[]>(path + '/provider-routes')
      .then(result => { if (live) setRoutes(result); })
      .catch(err => { if (live) setError(err.message); });
    return () => { live = false; };
  }, [path, retry]);

  async function prepare(event: FormEvent) {
    event.preventDefault();
    if (pending.current) return;
    pending.current = true;
    setBusy(true); setError(''); setGuide(null);
    try {
      setGuide(await contracts<Guide>(path + '/provider-guide', { revision: detail.revision, channel, acknowledged }));
    } catch (err) { setError(err instanceof Error ? err.message : 'Provider guidance unavailable.'); }
    finally { pending.current = false; setBusy(false); }
  }

  return <section aria-label="Provider action guide" className="contract-form">
    <h4>Continue with provider · {label(decision ?? 'UNDECIDED')}</h4>
    <p>For {view.term.terms.provider}{view.term.terms.plan && ' · ' + view.term.terms.plan}.
      Check your receipt or agreement to identify who actually bills you.</p>
    <p>This guide opens official guidance. You complete any action yourself. Your contract stays unchanged until you record provider confirmation.</p>
    {error && <p role="alert">{error} Use Back and reload the saved records if this term has changed.</p>}
    {!routes && !error && <p role="status">Loading billing channels…</p>}
    {!routes && error && <button type="button" onClick={() => { setError(''); setRetry(value => value + 1); }}>Retry guidance</button>}
    {routes && <form onSubmit={event => void prepare(event)}>
      <fieldset className="contract-form" disabled={busy}>
        <label>Who bills this subscription?<select required value={channel} onChange={event => {
          setChannel(event.target.value); setAcknowledged(false); setGuide(null); setError('');
        }}><option value="">Choose a billing channel</option>
          {routes.map(route => <option key={route.channel} value={route.channel}>{route.label}</option>)}
        </select></label>
        <label className="contract-check"><input type="checkbox" required checked={acknowledged} onChange={event => {
          setAcknowledged(event.target.checked); setGuide(null);
        }} />I have checked the billing channel and will approve any change with the provider myself.</label>
        <button type="submit" disabled={!channel || !acknowledged}>Prepare provider guidance</button>
      </fieldset>
    </form>}
    {guide && <div role="status">
      <h4>{guide.label}</h4><p>{guide.instruction}</p>
      <ul>{guide.reminders.map(reminder => <li key={reminder}>{reminder}</li>)}</ul>
      <p>Guidance checked {guide.checkedOn}. Provider pages and options can change.</p>
      {guide.url && <p><a href={guide.url} target="_blank" rel="noopener noreferrer" referrerPolicy="no-referrer">Open official provider guidance (new tab)</a></p>}
      <p>No action has been sent or confirmed by this app.</p>
      <div className="bill-actions">
        <button type="button" onClick={attempt}>Log what I attempted</button>
        <button type="button" onClick={confirm}>Record evidence received from provider</button>
      </div>
    </div>}
    <button type="button" onClick={back}>Back</button>
  </section>;
}
