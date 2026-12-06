import { useEffect, useState, type FormEvent } from 'react';
import { netWorth, type Report, type Editor, type Observation, type Value } from '../api/netWorth';
import { useIdentity } from '../api/access';

const currency = new Intl.NumberFormat('en-IE', {style:'currency',currency:'EUR'});
const money = (minor:number) => currency.format(minor / 100);
const today = () => new Intl.DateTimeFormat('sv-SE', {timeZone:'Europe/Dublin'}).format(new Date());
const kinds:Record<string,string> = {CASH:'Cash account', DEBT:'Debt account', PROPERTY:'Property', PENSION:'Pension pot', OTHER_ASSET:'Other asset', LIABILITY:'External liability'};
function Evidence({value}:{value:Value|null}) {
  if (!value) return <>No observation</>;
  return <>{money(value.signedMinor)}<small>{value.date} · {value.state.toLowerCase()}{value.stale ? ' · over a year old' : ''}</small><small>{value.source}</small></>;
}

function Comparison({query}:{query:string}) {
  const [report,setReport] = useState<Report|null>(null);
  const [error,setError] = useState('');
  useEffect(() => {
    let active = true;
    netWorth<Report>('?' + query).then(data => { if (active) setReport(data); })
      .catch(e => { if (active) setError(e.message); });
    return () => {active=false;};
  },[query]);
  if (error) return <p role="alert">{error}</p>;
  if (!report) return <p role="status">Loading balances…</p>;
  const points = [{date:report.from,...report.start},{date:report.to,...report.end}];
  const max = Math.max(1,...points.flatMap(p => [p.assetsMinor,p.liabilitiesMinor]));
  return <section aria-label="Balance sheet comparison" className="report-panel">
    <h3>Recorded net worth</h3>
    <div className="wealth-periods">{points.map((p,i) => <section key={i} aria-label={(i ? 'Ending' : 'Starting') + ' balance sheet'}>
      <h4>{p.date}</h4><strong>{money(p.netMinor)}</strong>
      <dl>{[['Assets',p.assetsMinor],['Liabilities',p.liabilitiesMinor]].map(([label,amount]) =>
        <div key={label}><dt>{label}</dt><dd>{money(Number(amount))}</dd><dd aria-hidden="true"><meter min={0} max={max} value={Number(amount)} /></dd></div>)}</dl>
    </section>)}</div>
    <p>Total change <b>{money(report.changeMinor)}</b> · Change on comparable balances <b>{money(report.comparableChangeMinor)}</b> · First recorded <b>{money(report.firstRecordedMinor)}</b></p>
    <p>First recorded shows balances without an observation at the start. Only accounts and holdings recorded in this scope are included.</p>
    {report.rows.length ? <div className="report-table" tabIndex={0} role="region" aria-label="Balance changes"><table>
      <thead><tr>{['Holding or account','Start','End','Change'].map(h => <th key={h}>{h}</th>)}</tr></thead>
      <tbody>{report.rows.map((r,i) => <tr key={i}><th scope="row">{r.name}<small>{kinds[r.kind]}</small>{r.references.map((v,j) => <small key={j}>{v}</small>)}</th>
        <td><Evidence value={r.start}/></td><td><Evidence value={r.end}/></td><td>{money(r.changeMinor)}<small>{r.start ? 'Comparable' : 'First recorded'}</small></td></tr>)}</tbody>
    </table></div> : <p>No recorded balances for this scope and date range.</p>}
    <a href={'/api/net-worth/export?' + query} download>Download comparison (JSON)</a>
  </section>;
}

function HoldingEditor({refresh}:{refresh:()=>void}) {
  const [data,setData] = useState<Editor|null>(null);
  const [selected,select] = useState('');
  const [history,setHistory] = useState<Observation[]>([]);
  const [reload,setReload] = useState(0);
  const [busy,setBusy] = useState(false);
  const [error,setError] = useState('');
  const [notice,setNotice] = useState('');
  const [createId,setCreateId] = useState(() => crypto.randomUUID());
  const [kind,setKind] = useState('PROPERTY');
  const h = data?.holdings.find(x => x.id === selected);
  useEffect(() => {
    let active = true;
    netWorth<Editor>('/editor').then(x => {if (active) setData(x);}).catch(e => {if (active) setError(e.message);});
    return () => {active=false;};
  },[reload]);
  useEffect(() => {
    let active=true;
    setHistory([]);
    if (selected) netWorth<Observation[]>('/holdings/' + selected + '/history')
      .then(x => {if (active) setHistory(x);}).catch(e => {if (active) setError(e.message);});
    return () => {active=false;};
  },[selected,reload]);
  async function mutate(action:()=>Promise<void>, message:string) {
    setBusy(true);setError('');setNotice('');
    try {
      await action();
      const next = await netWorth<Editor>('/editor');
      setData(next);setReload(n=>n+1);refresh();setNotice(message);
    } catch (e) {setError((e as Error).message);}
    finally {setBusy(false);}
  }
  async function refreshSaved() {
    setBusy(true);
    try {
      const current = await netWorth<Editor>('/editor');
      setData(current);
      // The PUT may have committed even if the browser never received its response.
      if (current.holdings.some(holding => holding.id === createId)) {
        select(createId);
        setCreateId(crypto.randomUUID());
        setNotice('Recovered the saved holding. Choose Add an external holding to enter another.');
      }
      setError('');
      setReload(n=>n+1);
      refresh();
    } catch (e) { setError((e as Error).message); }
    finally { setBusy(false); }
  }
  function save(event:FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    const valuation = { date:form.get('date'),amountEuro:form.get('amount'),source:form.get('source'),verified:form.get('state')==='VERIFIED' };
    void mutate(async () => {
      if (h) await netWorth('/holdings/' + h.id + '/valuations','POST',{revision:h.revision,valuation});
      else {
        await netWorth('/holdings/' + createId,'PUT',{name:form.get('name'),kind,slipId:form.get('slip')||null,valuation});
        select(createId);setCreateId(crypto.randomUUID());
      }
    },'Valuation saved.');
  }
  return <section className="report-panel" aria-label="Manage external holdings">
    <h3>External holdings</h3>
    <p>Add only holdings outside your ledger. Savings goals, debt statements and payslip contributions already refer to other balances.</p>
    {error && <div role="alert">{error} <button type="button" disabled={busy} onClick={()=>void refreshSaved()}>Refresh saved records</button></div>}
    {notice && <p role="status">{notice}</p>}
    {data && <fieldset disabled={busy}><legend>Manage valuations</legend>
      <label>Holding<select aria-label="Holding" value={selected} onChange={e=>{select(e.target.value);setError('');setNotice('');}}>
        <option value="">Add an external holding</option>{data.holdings.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</select></label>
      <form key={selected} onSubmit={save}>
      {!selected && <><label>Holding name<input name="name" required maxLength={100}/></label>
        <label>Holding type<select value={kind} onChange={e=>setKind(e.target.value)}>{Object.entries(kinds).slice(2).map(([v,n])=><option key={v} value={v}>{n}</option>)}</select></label>
        {kind==='PENSION' && <label>Supporting payslip<select name="slip"><option value="">None</option>{data.payslips.map(p=><option key={p.id} value={p.id}>{p.label}</option>)}</select></label>}</>}
      <label>Valuation date<input type="date" name="date" defaultValue={today()} max={today()} required/></label>
      <label>Value (€)<input name="amount" inputMode="decimal" required pattern="[0-9]+(\.[0-9]{1,2})?"/></label>
      <label>Valuation source<input name="source" maxLength={200} required/></label>
      <label>Evidence state<select name="state"><option value="ESTIMATED">Estimated</option><option value="VERIFIED">Verified against source</option></select></label>
      {selected && <p>Use the same date to correct an observation. Record zero on the settlement or disposal date.</p>}
      <button disabled={!!selected && !h}>{selected ? 'Save dated value' : 'Create private holding'}</button>
      </form>
      {h && <><h4>Visibility and evidence</h4>
        <p>{h.shared ? 'Shared with the household.' : 'Private to you.'} Sharing reveals the name, type, dated amounts and verification state. Source notes, correction history and payslip references stay private.</p>
        <button type="button" onClick={()=>void mutate(()=>netWorth('/holdings/' + h.id + '/sharing','PUT',{revision:h.revision,shared:!h.shared}),'Visibility updated.')}>{h.shared ? 'Make private' : 'Share holding with household'}</button>
        <details><summary>Valuation history</summary><ol>{history.map(o=><li key={o.revision}>{o.date} · {money(o.amountMinor)} · {o.verified?'Verified':'Estimated'} · {o.source} (revision {o.revision})</li>)}</ol></details>
      </>}
    </fieldset>}
  </section>;
}

export default function NetWorthWorkspace() {
  const identity=useIdentity();
  const day=today();
  const [from,setFrom]=useState(day.slice(0,4)+'-01-01');
  const [to,setTo]=useState(day);
  const [scope,setScope]=useState('VISIBLE');
  const [refresh,setRefresh]=useState(0);
  const query=new URLSearchParams({from,to,scope}).toString();
  return <section className="wealth-workspace"><h2>Net worth</h2>
    <p>Compare booked account balances and external valuations. Property and pension values do not change available-to-spend.</p>
    <div className="report-panel"><label>Starting date<input type="date" value={from} max={to} onChange={e=>setFrom(e.target.value)}/></label>
      <label>Ending date<input type="date" value={to} min={from} max={day} onChange={e=>setTo(e.target.value)}/></label>
      <label>Balance sheet scope<select value={scope} onChange={e=>setScope(e.target.value)}><option value="VISIBLE">All visible to me</option><option value="SHARED">Household shared only</option></select></label>
    </div>
    {from && to && from<=to && to<=day ? <Comparison key={query+refresh} query={query}/> : <p role="alert">Choose two ordered dates through today.</p>}
    {identity?.canEdit && scope==='VISIBLE' && <HoldingEditor refresh={()=>setRefresh(n=>n+1)}/>}
  </section>;
}
