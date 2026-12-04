export type Value = { signedMinor:number; date:string; state:string; stale:boolean; source:string };
export type Row = { name:string; kind:string; start:Value|null; end:Value; changeMinor:number; references:string[] };
export type Total = { assetsMinor:number; liabilitiesMinor:number; netMinor:number };
export type Report = { currency:string; changeMinor:number; from:string; to:string; scope:string; start:Total; end:Total; firstRecordedMinor:number; comparableChangeMinor:number; rows:Row[] };
export type Holding = { id:string; name:string; kind:string; revision:number; shared:boolean; slipId:string|null };
export type Editor = { holdings:Holding[]; payslips:{id:string;label:string}[] };
export type Observation = {revision:number; date:string; amountMinor:number; source:string; verified:boolean};

export async function netWorth<T>(path:string, method='GET', body?:unknown):Promise<T> {
  const response = await fetch('/api/net-worth' + path, { method,
    headers:body === undefined ? undefined : {'Content-Type':'application/json'},
    body:body === undefined ? undefined : JSON.stringify(body) });
  if (!response.ok) {
    const raw = await response.text();
    let message = raw;
    try { message=JSON.parse(raw).error || raw; } catch { /* filter returns plain text */ }
    throw new Error(message || 'Could not load net worth');
  }
  return response.status === 204 ? undefined as T : response.json();
}
