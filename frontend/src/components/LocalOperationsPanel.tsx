import { useEffect, useState } from 'react';
import { workspacePost } from '../api/workspace';


type Archive = { name:string; created:string; sha256:string };
type Status = { available:boolean; enabled:boolean; retentionDays:number; time:string;
  lastAttempt:string|null; lastVerified:string|null; nextDue:string|null; result:string;
  files:Archive[]; startup:string; version:string; zone:string };

function save(blob:Blob,name:string) {
  const url=URL.createObjectURL(blob);
  const a=document.createElement('a');a.href=url;a.download=name;a.click();
  setTimeout(()=>URL.revokeObjectURL(url),1000);
}
export default function LocalOperationsPanel() {
  const [status,setStatus]=useState<Status|null>(null);
  const [password,setPassword]=useState(''),[repeat,setRepeat]=useState('');
  const [identity,setIdentity]=useState(''),[retention,setRetention]=useState(30),[time,setTime]=useState('02:00');
  const [busy,setBusy]=useState(false),[message,setMessage]=useState(''),[error,setError]=useState('');
  const [file,setFile]=useState<File|null>(null);
  useEffect(()=>{fetch('/api/workspace/operations/status').then(async r=>{
    if(!r.ok)throw Error('Cannot read local operations');
    const data:Status=await r.json();setStatus(data);setRetention(data.retentionDays);setTime(data.time);
  }).catch(e=>setError(e.message));},[]);
  async function perform(fn:()=>Promise<void>) {
    setBusy(true);setError('');setMessage('');
    try{await fn();}catch(e){setError((e as Error).message);}finally{setBusy(false);}
  }
  async function action(path:string,body:unknown={}) {
    const r=await workspacePost('operations/'+path,body);setStatus(await r.json());
  }
  async function confirm() {
    const r=await fetch('/api/access/reauth',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password:identity})});
    if(!r.ok)throw Error('Password confirmation failed');
    setIdentity('');setMessage('Sensitive actions confirmed for five minutes.');
  }
  async function configure() {
    try {
      if(password!==repeat)throw Error('Backup passphrases must match');
      await action('configure',{password,retentionDays:retention,time});
      setMessage('Daily backup enabled while the application is running.');
    } finally {setPassword('');setRepeat('');}
  }
  async function verify(name?:string) {
    try {
      if(name)await workspacePost('operations/verify',{name,password});
      else {
        if(!file||file.size>10*1024*1024)throw Error('Choose a backup up to 10 MiB');
        const bytes=new Uint8Array(await file.arrayBuffer());let binary='';
        for(let i=0;i<bytes.length;i+=8192)binary+=String.fromCharCode(...bytes.subarray(i,i+8192));
        await workspacePost('operations/verify',{password,backup:btoa(binary)});
      }
      setMessage('Archive authentication and manifest verified. Full validation occurs on restore.');
    } finally {setPassword('');setRepeat('');}
  }
  return <section className="recovery-panel">
    <h3>Local health & scheduled backups</h3>
    <p>Daily backups run while the app is open. A missed run is attempted after the next startup. Closing the console stops scheduling. Keep an encrypted copy on another device and store its passphrase separately.</p>
    {status&&<p style={{overflowWrap:'anywhere'}}>Startup {status.startup} · Release {status.version} · {status.result}<br/>
      Last attempt {status.lastAttempt??'Never'} · Last verified {status.lastVerified??'Never'} · Next due {status.nextDue??'None'}</p>}
    {status&&!status.available&&<p>Installed local operations storage is unavailable. Use the manual backup above.</p>}
    <label>Current workspace password<input type="password" autoComplete="current-password" value={identity} onChange={e=>setIdentity(e.target.value)}/></label>
    <button disabled={busy||!identity} onClick={()=>perform(confirm)}>Confirm sensitive actions</button>
    <label>Scheduled backup passphrase<input type="password" autoComplete="new-password" value={password} onChange={e=>setPassword(e.target.value)} maxLength={256}/></label>
    <label>Repeat scheduled backup passphrase<input type="password" autoComplete="new-password" value={repeat} onChange={e=>setRepeat(e.target.value)} maxLength={256}/></label>
    <label>Daily time ({status?.zone??'household local time'})<input type="time" value={time} onChange={e=>setTime(e.target.value)}/></label>
    <label>Retention days<input type="number" min={1} max={365} value={retention} onChange={e=>setRetention(Number(e.target.value))}/></label>
    <p>Opting in stores the passphrase using Windows current-user protection. Software running as your Windows user may access it. If protection becomes unavailable, configure again.</p>
    <button disabled={busy||!status?.available||password.length<16||password!==repeat} onClick={()=>perform(configure)}>Enable or update daily backup</button>
    <button disabled={busy||!status?.enabled} onClick={()=>perform(async()=>{await action('run');setMessage('Backup created and verified.');})}>Back up now</button>
    <button disabled={busy||!status?.enabled} onClick={()=>perform(async()=>{await action('disable');setMessage('Schedule disabled and protected passphrase removed.');})}>Disable schedule</button>
    {status?.files.map(f=><article key={f.name}><p>{f.created} · {f.name}</p>
      <button disabled={busy} onClick={()=>perform(async()=>{const r=await workspacePost('operations/download',{name:f.name});save(await r.blob(),f.name);})}>Save encrypted copy</button>
      <button disabled={busy||password.length<16} onClick={()=>perform(()=>verify(f.name))}>Verify with passphrase</button>
      <button disabled={busy} onClick={()=>perform(async()=>{await action('forget',{name:f.name});setMessage('Entry forgotten. The encrypted file was left in place.');})}>Forget entry (keep file)</button></article>)}
    <label>Verify an external backup<input type="file" accept=".hfb" onChange={e=>setFile(e.target.files?.[0]??null)}/></label>
    <button disabled={busy||!file||password.length<16} onClick={()=>perform(()=>verify())}>Verify file</button>
    <button disabled={busy} onClick={()=>perform(async()=>{const r=await workspacePost('operations/support',{});save(await r.blob(),'household-support.json');})}>Export redacted support diagnostics</button>
    {message&&<p role="status">{message}</p>}{error&&<p role="alert">{error}</p>}
  </section>;
}
