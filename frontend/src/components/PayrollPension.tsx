import { useState } from 'react';
import { payroll, type Slip, type Comparison, type Run } from '../api/payroll';
import { money, parseMoney } from '../domain/money';

export default function PayrollPension({ slip, run, openPlan }: {
  slip: Slip; run: Run; openPlan: (id: string) => void;
}) {
  const [values, setValues] = useState({
    asOf: '', certainty: '', age: '', earnings: '', prior: '', extra: '', rate: '', source: '',
  });
  const [preview, setPreview] = useState<Comparison | null>(null);
  function edit(key: keyof typeof values, value: string) {
    setValues({ ...values, [key]: value });
    setPreview(null);
  }
  function input() {
    return {
      slipId: slip.id, revision: slip.revision, asOf: values.asOf, certainty: values.certainty,
      age: values.age === '' ? null : Number(values.age), rate: values.rate === '' ? null : Number(values.rate),
      earningsMinor: parseMoney(values.earnings, 'Relevant annual earnings'),
      priorMinor: parseMoney(values.prior, 'Prior eligible contributions'),
      extraMinor: parseMoney(values.extra, 'Extra employee contribution'), source: values.source.trim(),
    };
  }
  return <section className="payroll-card" aria-label="Pension comparison">
    <h3>Compare a pension contribution</h3>
    <p>Model an extra contribution for one Irish employment in 2026. Include this payslip in prior contributions where applicable.</p>
    <form onSubmit={e => { e.preventDefault(); void run(async () => {
      setPreview(null);
      setPreview(await payroll<Comparison>('/compare', 'POST', input()));
    }); }}>
      <div className="payroll-grid">
        <label>Assumptions date<input required type="date" min="2026-01-01" max="2026-12-31" value={values.asOf} onChange={e => edit('asOf', e.target.value)} /></label>
        <label>Assumption status<select required value={values.certainty} onChange={e => edit('certainty', e.target.value)}>
          <option value="">Choose status</option><option value="ESTIMATED">Estimated</option><option value="CONFIRMED">Confirmed</option>
        </select></label>
        <label>Age in tax year<input required type="number" min="0" max="120" value={values.age} onChange={e => edit('age', e.target.value)} /></label>
        {([['earnings', 'Relevant annual earnings (€)'], ['prior', 'Prior eligible contributions (€)'], ['extra', 'Extra employee contribution (€)']] as const).map(([key, label]) =>
          <label key={key}>{label}<input required inputMode="decimal" value={values[key]} onChange={e => edit(key, e.target.value)} /></label>)}
        <label>Assumed income-tax rate (%)<select required value={values.rate} onChange={e => edit('rate', e.target.value)}>
          <option value="">Choose rate</option>{[0, 20, 40].map(rate => <option key={rate} value={rate}>{rate}%</option>)}
        </select></label>
        <label>Assumption source<input required maxLength={240} value={values.source} onChange={e => edit('source', e.target.value)} /></label>
      </div>
      <button type="submit">Calculate comparison</button>
    </form>
    {preview && <section aria-label="Comparison result">
      <dl className="payroll-facts">
        {([['Annual eligible cap', preview.capMinor], ['Eligible extra contribution', preview.eligibleMinor],
          ['Estimated income-tax relief', preview.reliefMinor], ['Cost before relief', preview.immediateCostMinor],
          ['Estimated cost after relief', preview.estimatedCostMinor]] as const).map(([label, amount]) =>
          <div key={label}><dt>{label}</dt><dd>{money(amount)}</dd></div>)}
      </dl>
      <p>{preview.formula}</p><p>{preview.limitations}</p>
      <button onClick={() => void run(async () => {
        const saved = await payroll<{ id: string }>('/plan', 'POST', input());
        openPlan(saved.id);
      })}>Save to Financial plans</button>
    </section>}
  </section>;
}
