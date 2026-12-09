import {useEffect,useState} from 'react';
import {commitments,CommitmentError} from '../api/commitments';
import {money,minorToInput} from '../domain/money';

type Selection={occurrenceId:string;completeOccurrenceIds:string[];completePayments:boolean};
type Sample={occurrenceId:string;entryId:string|null;period:string;paidOn:string;amountMinor:number;eligible:boolean;exclusion:string|null};
type Evidence={selection:Selection;commitmentRevision:number;accountRevision:number;regimeFrom:string;asOf:string;scheduledPeriods:number;samples:Sample[];suggestedMinor:number|null;minimumMinor:number|null;maximumMinor:number|null;status:string;method:string;warnings:string[]};
type Decision={id:string;recordedAt:string;action:string;reason:string;evidence:Evidence;previousMinor:number;dueDate:string;acceptedMinor:number|null};
type View={fingerprint:string;revision:number;currentMinor:number;dueDate:string;canAccept:boolean;evidence:Evidence;history:{decision:Decision;actualMinor:number|null;varianceMinor:number|null}[]};
type Save={revision:number;operationId:string;fingerprint:string;action:string;amountEuro:string|null;reason:string;selection:Selection};

export default function VariableBillEstimate({occurrenceId,changed}:{occurrenceId:string;changed:()=>Promise<void>}){
 const [view,setView]=useState<View|null>(null),[selection,setSelection]=useState<Selection>({occurrenceId,completeOccurrenceIds:[],completePayments:false});
 const [amount,setAmount]=useState(''),[reason,setReason]=useState(''),[busy,setBusy]=useState(false),[error,setError]=useState(''),[message,setMessage]=useState(''),[pending,setPending]=useState<Save|null>(null);
 function fail(e:unknown){setError((e as Error).message);if(e instanceof CommitmentError&&e.status>=400&&e.status<500)setPending(null);if(e instanceof CommitmentError&&(e.status===401||e.status===403||/Source account|restricted/.test(e.message))){setView(null);setSelection({occurrenceId,completeOccurrenceIds:[],completePayments:false});setAmount('');setReason('');setPending(null);}}
 async function run(action:()=>Promise<void>){setBusy(true);setError('');setMessage('');try{await action();}catch(e){fail(e);}finally{setBusy(false);}}
 async function reload(){const next=await commitments<View>('/estimates?id='+encodeURIComponent(occurrenceId));setView(next);setSelection(next.evidence.selection);setAmount('');}
 useEffect(()=>{let alive=true;setView(null);setError('');commitments<View>('/estimates?id='+encodeURIComponent(occurrenceId)).then(v=>{if(alive){setView(v);setSelection(v.evidence.selection);}}).catch(e=>{if(alive)fail(e);});return()=>{alive=false;};},[occurrenceId]);
 function select(next:Selection){setSelection(next);setView(v=>v?{...v,evidence:{...v.evidence,status:'UNPREVIEWED'}}:v);setAmount('');}
 async function save(request:Save){
   setPending(request);const next=await commitments<View>('/estimates/decision',request);
   setPending(null);setView(next);setSelection(next.evidence.selection);setAmount('');
   setMessage(request.action==='ACCEPT'?'Estimate accepted for this occurrence. Due date retained.':'Estimate dismissed. Forecast amount retained.');await changed();
 }
 return <section aria-label="Variable bill estimate"><h3>Estimate this bill from payment history</h3>
 <p>Review complete comparable payments, then accept an amount for this occurrence. You can keep the manual estimate.</p>
 {error&&<p role="alert">{error}</p>}{message&&<p role="status">{message}</p>}
 {pending?<div><p>Save outcome may be unknown. Recover this exact decision before making another.</p><button disabled={busy} onClick={()=>void run(()=>save(pending))}>Recover estimate decision</button></div>:<button disabled={busy} onClick={()=>void run(reload)}>Refresh estimate evidence</button>}
 {view&&<>{!view.canAccept&&<p>This occurrence cannot take another estimate: it is cancelled, settled, skipped, overdue or beyond the planning horizon. Saved decisions remain below.</p>}<p>Current forecast: {money(view.currentMinor)} due {view.dueDate}. Evidence regime begins {view.evidence.regimeFrom}.</p>
 <fieldset disabled={busy||!!pending}><legend>Complete comparable bill payments</legend>
 {!view.evidence.samples.length&&<p>No comparable matched history. Keep or edit the manual estimate.</p>}
 {view.evidence.samples.map(s=><div key={s.occurrenceId}>{s.eligible?<label><input type="checkbox" checked={selection.completeOccurrenceIds.includes(s.occurrenceId)} onChange={e=>select({...selection,completeOccurrenceIds:e.target.checked?[...selection.completeOccurrenceIds,s.occurrenceId]:selection.completeOccurrenceIds.filter(id=>id!==s.occurrenceId)})}/>Full bill for {s.period}: paid {money(s.amountMinor)} on {s.paidOn}</label>:<p>{s.period}: {s.exclusion}</p>}</div>)}
 <label><input type="checkbox" checked={selection.completePayments} onChange={e=>select({...selection,completePayments:e.target.checked})}/>I confirm the selected payments are complete comparable bills, not partial payments.</label>
 <button onClick={()=>void run(async()=>{const next=await commitments<View>('/estimates/preview',selection);setView(next);setAmount(next.evidence.suggestedMinor===null?'':minorToInput(next.evidence.suggestedMinor));})}>Preview bill estimate</button>
 <p>{selection.completeOccurrenceIds.length} selected of {view.evidence.scheduledPeriods} scheduled periods. This is not statement coverage.</p>
 {view.evidence.status==='AVAILABLE'?<><p>Suggested {money(view.evidence.suggestedMinor!)}. Selected range {money(view.evidence.minimumMinor!)} to {money(view.evidence.maximumMinor!)}.</p><p>{view.evidence.method}</p></>:<p>{view.evidence.status==='UNPREVIEWED'?'Selection changed. Preview again before deciding.':'Estimate unavailable until enough recent complete payments are selected and previewed.'}</p>}
 {view.evidence.warnings.map(w=><p key={w}>{w}</p>)}
 <label>Amount to accept EUR<input inputMode="decimal" value={amount} onChange={e=>setAmount(e.target.value)}/></label>
 <label>Estimate decision reason<input maxLength={200} value={reason} onChange={e=>setReason(e.target.value)}/></label>
 <button disabled={!view.canAccept||view.evidence.status!=='AVAILABLE'||!amount||!reason.trim()} onClick={()=>void run(()=>save({revision:view.revision,operationId:crypto.randomUUID(),fingerprint:view.fingerprint,action:'ACCEPT',amountEuro:amount,reason,selection}))}>Accept amount for this occurrence</button>
 <button disabled={view.evidence.status==='UNPREVIEWED'||!reason.trim()} onClick={()=>void run(()=>save({revision:view.revision,operationId:crypto.randomUUID(),fingerprint:view.fingerprint,action:'DISMISS',amountEuro:null,reason,selection:view.evidence.selection}))}>Dismiss estimate</button>
 </fieldset>
 {!!view.history.length&&<section aria-label="Estimate decision history"><h4>Saved estimate decisions</h4><p>Each comparison uses the particular decision below. Later manual amounts may supersede it.</p>{view.history.map(({decision:d,actualMinor,varianceMinor})=><details key={d.id}><summary>{d.recordedAt}: {d.action} {d.acceptedMinor===null?'':money(d.acceptedMinor)}</summary><p>Decision {d.id}. Previous {money(d.previousMinor)} due {d.dueDate}. {d.reason}</p><p>Suggested then: {d.evidence.suggestedMinor===null?'unavailable':money(d.evidence.suggestedMinor)}. {d.evidence.method}</p>{d.evidence.samples.filter(s=>d.evidence.selection.completeOccurrenceIds.includes(s.occurrenceId)).map(s=><p key={s.occurrenceId}>Period {s.period}, paid {s.paidOn}: {money(s.amountMinor)}</p>)}{d.evidence.warnings.map(w=><p key={w}>{w}</p>)}{actualMinor!==null&&<p>Matched actual {money(actualMinor)}{varianceMinor===null?'':'; actual minus this decision '+money(varianceMinor)}</p>}</details>)}</section>}
 </>}
 </section>;
}
