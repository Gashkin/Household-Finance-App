import { useEffect, useState } from 'react';
import { loadClaimOutlook, type ExpectedClaim } from '../api/claims';
import { todayInDublin } from '../domain/dates';
import { money } from '../domain/money';

export default function ClaimOutlook({ through, openClaim }: { through: string; openClaim: (id: string) => void }) {
  const [claims, setClaims] = useState<ExpectedClaim[] | null>(null);
  const [error, setError] = useState('');
  const [generation, setGeneration] = useState(0);
  useEffect(() => {
    let active = true;
    setError(''); setClaims(null);
    loadClaimOutlook().then(data => { if (active) setClaims(data); })
      .catch(e => { if (active) setError(e instanceof Error ? e.message : 'Could not load expected reimbursements.'); });
    return () => { active = false; };
  }, [generation]);
  const pending = claims?.filter(c => (c.uncertainMinor > 0 || c.stale && ['SUBMITTED', 'QUERIED', 'APPROVED'].includes(c.decision))
    && (!c.expectedDate || !through || c.expectedDate <= through));
  const today = todayInDublin();
  return <section aria-label="Expected reimbursements" className="payroll-card">
    <h3>Expected reimbursements</h3>
    <p>These household claims are excluded from projected cash. Reviewed bank receipts reduce the expected amount.</p>
    {error ? <><p role="alert">{error}</p><button onClick={() => setGeneration(g => g + 1)}>Retry expected reimbursements</button></> :
      !pending ? <p>Loading expected reimbursements…</p> : !pending.length ?
        <p>No open expectations in this outlook.</p> :
        <ul>{pending.map(c => <li key={c.id}><button onClick={() => openClaim(c.id)}>{c.payer}</button>
          {' · '}{c.stale ? 'Withheld pending evidence review' : money(c.uncertainMinor)}
          {' · '}{c.expectedDate ? (c.expectedDate < today ? 'Overdue since ' : 'Expected ') + c.expectedDate : 'No expected date'}
        </li>)}</ul>}
  </section>;
}
