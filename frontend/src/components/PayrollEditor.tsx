import { useState } from 'react';
import { amountLabels, fields, frequencies, payroll, PayrollError, type Receipt, type Field, type Slip, type Run,
  type Workspace, type Extraction, type LocalTools } from '../api/payroll';
import { minorToInput, money, parseMoney } from '../domain/money';

type Props = {
  slip?: Slip; workspace: Workspace; tools: LocalTools | null; run: Run;
  reopen: () => Promise<void>; cancel: () => void; saved: (job: string, date: string, reference: string) => Promise<void>;
};
type Labels = Partial<Record<Field, string>>;

function inputAmount(key: Field, minor: number): string {
  return key === 'deductionsMinor' && minor < 0 ? '-' + minorToInput(-minor) : minorToInput(minor);
}

function reviewedAmount(key: Field, value: string): number | null {
  const clean = value.trim();
  if (!clean) return null;
  if (key === 'deductionsMinor' && clean.startsWith('-')) return -parseMoney(clean.slice(1), amountLabels[key]);
  return parseMoney(clean, amountLabels[key]);
}

function sameReceipt(previous: Receipt, current: Receipt) {
  return previous.date === current.date && previous.description === current.description
    && previous.amountMinor === current.amountMinor;
}

function fileContents(file: File): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).split(',')[1]);
    reader.onerror = () => reject(new Error('Could not read the selected document.'));
    reader.readAsDataURL(file);
  });
}

export default function PayrollEditor({ slip, workspace, tools, run, cancel, saved, reopen }: Props) {
  const [job, setJob] = useState(slip?.job ?? '');
  const [reference, setReference] = useState(slip?.reference ?? '');
  const [date, setDate] = useState(slip?.date ?? '');
  const [frequency, setFrequency] = useState(slip?.frequency ?? '');
  const [payRun, setPayRun] = useState(slip ? slip.regularRun ? 'REGULAR' : 'OFF_CYCLE' : '');
  const [layout, setLayout] = useState(slip?.layout ?? '');
  const [receiptId, setReceiptId] = useState(slip?.receiptId ?? '');
  // Hold the displayed receipt evidence through save. Only an explicit refresh replaces it.
  const [bankWorkspace, setBankWorkspace] = useState(workspace);
  const [changedReceipts, setChangedReceipts] = useState<string[]>([]);
  const [confirmReceiptChange, setConfirmReceiptChange] = useState(false);
  const [conflict, setConflict] = useState(false);
  const [bankNotice, setBankNotice] = useState('');
  const [file, setFile] = useState<File | null>(null);
  const [retain, setRetain] = useState(false);
  const [preview, setPreview] = useState<Extraction | null>(null);
  const [labels, setLabels] = useState<Labels | null>(null);
  const [mappingNotice, setMappingNotice] = useState('');
  const [amounts, setAmounts] = useState<Record<Field, string>>(() => Object.fromEntries(fields.map(key =>
    [key, slip?.amounts[key] == null ? '' : inputAmount(key, slip.amounts[key])])) as Record<Field, string>);
  const [autoFields, setAutoFields] = useState<Field[]>([]);

  function clearSuggestions() {
    setAmounts(current => {
      const updated = { ...current };
      for (const key of autoFields) updated[key] = '';
      return updated;
    });
    setAutoFields([]);
    setPreview(null);
  }
  async function extract() {
    if (!file) return;
    if (file.size > 1024 * 1024) throw new Error('Choose a document up to 1 MiB or enter the amounts manually.');
    const data = new FormData();
    data.append('file', file);
    data.append('layout', layout.trim());
    const result = await payroll<Extraction>('/extract', 'POST', data);
    const updated = { ...amounts };
    const suggested: Field[] = [];
    for (const key of fields) {
      if (updated[key] && !autoFields.includes(key)) continue;
      const field = result.fields[key];
      updated[key] = field?.minor != null && !field.ambiguous ? inputAmount(key, field.minor) : '';
      if (updated[key]) suggested.push(key);
    }
    setAmounts(updated);
    setAutoFields(suggested);
    setPreview(result);
  }
  const latestSlip = bankWorkspace.slips.find(s => s.id === slip?.id);
  const staleSlip = !!slip && slip.revision !== latestSlip?.revision;
  const eligible = bankWorkspace.receipts.filter(r => !bankWorkspace.slips.some(s => s.id !== slip?.id && s.receiptId === r.id));
  const selectedReceipt = eligible.find(r => r.id === receiptId);
  const linkedReceiptChanged = !!selectedReceipt && receiptId === latestSlip?.receiptId && latestSlip.bankState === 'CHANGED';
  const newSelectionChanged = !!selectedReceipt && receiptId !== latestSlip?.receiptId && changedReceipts.includes(receiptId);

  async function refreshReceipts() {
    const next = await payroll<Workspace>();
    const prior = new Map(bankWorkspace.receipts.map(r => [r.id, r]));
    const changed = next.receipts.filter(r => {
      const earlier = prior.get(r.id);
      return earlier && !sameReceipt(earlier, r);
    });
    setChangedReceipts(previous => [...new Set([...previous, ...changed.map(r => r.id)])]);
    setBankWorkspace(next); setConfirmReceiptChange(false); setConflict(false);
    setBankNotice('Bank evidence refreshed. Your payslip edits are still here.');
  }
  async function save() {
    const body = {
      id: slip?.id ?? null, revision: slip?.revision ?? null, job: job.trim(), date, reference: reference.trim(),
      frequency, layout: layout.trim() || 'Manual', regularRun: payRun === 'REGULAR', receiptId: receiptId || null,
      expectedReceipt: selectedReceipt ?? null, confirmReceiptChange,
      amounts: Object.fromEntries(fields.map(key => [key, reviewedAmount(key, amounts[key])])),
      ...(retain && file ? { originalType: file.type, originalBase64: await fileContents(file) } : {}),
    };
    try {
      await payroll('/slips', 'POST', body);
    } catch (error) {
      if (error instanceof PayrollError && error.status === 409) {
        setConfirmReceiptChange(false); setConflict(true); setBankNotice('');
      }
      throw error;
    }
    await saved(body.job, date, body.reference);
  }

  return <form className="payroll-card" onSubmit={e => { e.preventDefault(); void run(save); }}>
    <h3>{slip ? 'Correct reviewed payslip' : 'New payslip'}</h3>
    <div className="payroll-grid">
      <label>Job or pay source<input required maxLength={80} value={job} onChange={e => setJob(e.target.value)} /></label>
      <label>Payslip reference<input required maxLength={80} value={reference} onChange={e => setReference(e.target.value)} /></label>
      <label>Pay date<input required type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
      <label>Pay frequency<select required value={frequency} onChange={e => setFrequency(e.target.value)}>
        <option value="">Choose frequency</option>{Object.entries(frequencies).map(([v, label]) => <option key={v} value={v}>{label}</option>)}
      </select></label>
      <label>Pay run<select required value={payRun} onChange={e => setPayRun(e.target.value)}>
        <option value="">Choose pay run</option><option value="REGULAR">Regular</option><option value="OFF_CYCLE">Off-cycle or bonus only</option>
      </select></label>
    </div>
    <section aria-label="Local extraction" className="payroll-section">
      <h4>Read a payslip locally</h4>
      <p>Enter amounts below or extract the first PDF page or an image. PDF text reader {tools ? tools.pdf ? 'available' : 'unavailable' : 'status unavailable'}. Image OCR {tools ? tools.ocr ? 'available' : 'unavailable' : 'status unavailable'}.</p>
      <div className="payroll-grid">
        <label>Layout name<input maxLength={80} placeholder="Optional" value={layout} onChange={e => {
          clearSuggestions(); setLayout(e.target.value); setLabels(null); setMappingNotice('');
        }} /></label>
        <label>Payslip document<input type="file" accept=".pdf,.png,.jpg,.jpeg,application/pdf,image/png,image/jpeg" onChange={e => {
          clearSuggestions(); setFile(e.target.files?.[0] ?? null); setRetain(false);
        }} /></label>
      </div>
      <button type="button" disabled={!file} onClick={() => void run(extract)}>Extract fields</button>
      {file && (file.size <= 160 * 1024
        ? <label className="payroll-check"><input type="checkbox" checked={retain} onChange={e => setRetain(e.target.checked)} />
          {slip?.hasOriginal ? 'Replace the retained original with this document' : 'Keep this original with the reviewed payslip'}</label>
        : <p>This file exceeds the 160 KiB retention limit. You can still review extracted fields from a file up to 1 MiB.</p>)}
      {preview && <><p role="status">{preview.notice}</p>{preview.lines.length > 0 &&
        <details open><summary>Extracted source lines</summary><pre>{preview.lines.join('\n')}</pre></details>}</>}
      {layout.trim() && <div>
        <button type="button" onClick={() => void run(async () => {
          const result = await payroll<{ labels: Labels }>('/layout?layout=' + encodeURIComponent(layout.trim()));
          setLabels(result.labels); setMappingNotice('');
        })}>Edit remembered labels</button>
        {labels && <section>
          <p>Enter the current-period label printed on this layout for each field you want to remember. Leave a label empty to remove that mapping.</p>
          <div className="payroll-grid">{fields.map(key => <label key={key}>{amountLabels[key]} source label
            <input maxLength={64} value={labels[key] ?? ''} onChange={e => setLabels({ ...labels, [key]: e.target.value })} /></label>)}</div>
          <button type="button" onClick={() => void run(async () => {
            await payroll('/layout', 'PUT', { layout: layout.trim(), labels: Object.fromEntries(
              Object.entries(labels).filter(([, value]) => value.trim()).map(([key, value]) => [key, value.trim()])) });
            setLabels(null); setMappingNotice('Labels saved. Extract again to apply them.');
          })}>Save remembered labels</button>
        </section>}
        {mappingNotice && <p role="status">{mappingNotice}</p>}
      </div>}
    </section>
    <section aria-label="Reviewed amounts" className="payroll-section">
      <h4>Current-period amounts</h4>
      <p>Leave unknown amounts blank. Enter 0 only when you have confirmed zero. Exclude the employee pension from other deductions, and exclude benefits in kind from regular cash gross. Enter a tax refund as a negative amount in other deductions.</p>
      <div className="payroll-grid">{fields.map(key => <div key={key}>
        <label>{amountLabels[key]} (€)<input inputMode="decimal" value={amounts[key]} onChange={e => {
          setAmounts({ ...amounts, [key]: e.target.value }); setAutoFields(autoFields.filter(f => f !== key));
        }} /></label>
        {preview && <small>{preview.fields[key]?.ambiguous ? 'Ambiguous — review the source line' :
          preview.fields[key]?.minor == null ? 'No candidate found' : 'Source: ' + preview.fields[key].label + ' · ' + money(preview.fields[key].minor!)}</small>}
      </div>)}</div>
      <label>Bank receipt<select value={receiptId} onChange={e => {
        setReceiptId(e.target.value); setConfirmReceiptChange(false);
      }}>
        <option value="">Unmatched</option>
        {receiptId && !selectedReceipt && <option disabled value={receiptId}>Selected bank receipt is unavailable</option>}
        {eligible.map(r => <option key={r.id} value={r.id}>{r.date} · {r.description} · {money(r.amountMinor)}</option>)}
      </select></label>
      {receiptId && !selectedReceipt && <p>Choose another receipt or select Unmatched before saving.</p>}
      {selectedReceipt && (linkedReceiptChanged || newSelectionChanged) && <>
        <label className="payroll-check"><input type="checkbox" checked={confirmReceiptChange}
          onChange={e => setConfirmReceiptChange(e.target.checked)} />
          I reviewed the changed receipt: {selectedReceipt.date} · {selectedReceipt.description} · {money(selectedReceipt.amountMinor)}
        </label>
        {linkedReceiptChanged && <p>Leave this unchecked to save other edits and keep the bank receipt flagged for review.</p>}
      </>}
      <button type="button" onClick={() => void run(refreshReceipts)}>Refresh bank evidence</button>
      {conflict && <p>Refresh the evidence before saving again. Your draft is still here.</p>}
      {bankNotice && <p role="status">{bankNotice}</p>}
      {staleSlip && <p>This payslip has a newer saved revision. Your draft is still visible for comparison.
        <button type="button" onClick={() => void run(reopen)}>Discard draft and reopen latest payslip</button></p>}
    </section>
    <div className="payroll-actions"><button type="submit"
      disabled={conflict || staleSlip || (!!receiptId && !selectedReceipt) || (newSelectionChanged && !confirmReceiptChange)}>Save reviewed payslip</button>
      <button type="button" onClick={cancel}>Discard edits</button></div>
  </form>;
}
