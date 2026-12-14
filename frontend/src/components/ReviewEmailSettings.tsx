import { useEffect, useState, type FormEvent } from 'react';
import { useIdentity } from '../api/access';
import { contracts } from '../api/contracts';

type Status = { configured: boolean; address: string; verified: boolean; enabled: boolean;
  deliveries: { STATE: string; TOTAL: number }[] };

export function ReviewEmailSettings({ initialOpen }: { initialOpen: boolean }) {
  const risks = useIdentity()?.modules.flatMap(module => module.pages).find(page => page.id === 'risks');
  const [status, setStatus] = useState<Status | null>(null);
  const [address, setAddress] = useState('');
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  async function reload() {
    const saved = await contracts<Status>('/reminders');
    setStatus(saved); setAddress(saved.address);
  }
  useEffect(() => { let active = true;
    void contracts<Status>('/reminders').then(saved => { if (active) { setStatus(saved); setAddress(saved.address); } })
      .catch(() => { if (active) setError('Email reminder settings could not be loaded.'); });
    return () => { active = false; };
  }, []);
  async function change(path: string, body: unknown, success: string) {
    setBusy(true); setError(''); setMessage('');
    try { await contracts('/reminders' + path, body); await reload(); setMessage(success); setCode(''); }
    catch (e) { setError(e instanceof Error ? e.message : 'The change could not be confirmed. Reload saved settings.'); }
    finally { setBusy(false); }
  }
  function verifyAddress(event: FormEvent) {
    event.preventDefault(); void change('/verification', { address }, 'Verification email requested. Check your inbox for the code.');
  }
  return <details className="bill-row" open={initialOpen}>
    <summary>Email reminders</summary>
    <p>Opt in to a generic email when a contract or subscription review is due. Emails contain no provider, plan,
      cost or account details. Sending shares your email address with the configured mail provider.</p>
    <p>The app must be running with internet access. After a stop it checks for due reviews when it starts again.</p>
    {error && <p role="alert">{error}</p>}{message && <p role="status">{message}</p>}
    <button type="button" disabled={busy} onClick={() => { void reload().then(() => setError('')).catch(() => setError('Settings unavailable.')); }}>Reload saved settings</button>
    {status && <fieldset disabled={busy}>
      <p>{status.configured ? (status.enabled ? 'Email reminders are on.' : 'Email reminders are off.')
        : 'Email sending is not configured on this installation. Ask the operator to configure it.'}</p>
      {status.configured && <>
        {risks && <p>Requesting a new code switches off money risk emails, even for the same address.
          After verification, return to <a href={risks.path}>Money risks</a> to enable them separately.</p>}
        <form onSubmit={verifyAddress}>
          <label>Email address<input type="email" required maxLength={254} value={address} onChange={e => setAddress(e.target.value)} /></label>
          <button type="submit">Send verification code</button>
        </form>
        {!status.verified && status.address && <form onSubmit={e => { e.preventDefault(); void change('/verify', { code }, 'Email verified. You can now enable reminders.'); }}>
          <label>Verification code<input required inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{8}" maxLength={8} value={code} onChange={e => setCode(e.target.value)} /></label>
          <button type="submit">Verify email</button>
        </form>}
        {status.verified && <p>Verified address: {status.address}</p>}
        {status.verified && !status.enabled && <button type="button" onClick={() => void change('/consent', { enabled: true }, 'Email reminders enabled.')}>Enable email reminders</button>}
      </>}
      {status.enabled && <button type="button" onClick={() => void change('/consent', { enabled: false }, 'Email reminders disabled; pending sends suppressed.')}>Disable email reminders</button>}
      {status.deliveries.length > 0 && <><p>Delivery history (accepted means the mail provider accepted the message, not proof of inbox delivery):</p>
        <ul>{status.deliveries.map(item => <li key={item.STATE}>{item.STATE.toLowerCase()}: {item.TOTAL}</li>)}</ul>
        <p>Failed or unknown deliveries need an operator check. Pending sends are not retried indefinitely.</p></>}
    </fieldset>}
  </details>;
}
