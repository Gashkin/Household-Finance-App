import { useEffect, useState } from 'react';
import { ledger, type Activity } from '../api/ledger';
import { minorToInput, money, parseMoney } from '../domain/money';

type Allocation = { categoryId: string; amountMinor: number };
type Line = { categoryId: string; amountEuro: string };
export type SplitEntry = Activity & {
  accountId: string;
  categoryId: string | null;
  reviewState: string;
  linkedEntryId: string | null;
  linkType: string | null;
  allocationRevision: number;
  allocations: Allocation[];
};
type Category = { id: string; name: string; parentId: string | null; retired: boolean };
type Choice = { id: string; name: string; limit?: number };
type Details = { revision: number; purchase: SplitEntry; refunds: SplitEntry[] };

const path = (id: string) => '/review/activity/' + id + '/split';
const blank = (): Line => ({ categoryId: '', amountEuro: '' });
const toLines = (allocations: Allocation[]): Line[] => allocations.map(line => ({
  categoryId: line.categoryId, amountEuro: minorToInput(line.amountMinor),
}));
const categoryLabel = (category: Category, categories: Category[]) => {
  const parent = categories.find(c => c.id === category.parentId);
  return (parent ? parent.name + ' / ' : '') + category.name + (category.retired ? ' (retired)' : '');
};

export function canSplit(entry: SplitEntry) {
  return entry.status === 'BOOKED' && entry.kind === 'ACTIVITY' && entry.amountMinor < 0 && !entry.linkedEntryId;
}

function cents(line: Line): number | null {
  try {
    return parseMoney(line.amountEuro, 'Allocation');
  } catch {
    return null;
  }
}

function remaining(lines: Line[], total: number) {
  return lines.reduce((amount, line) => amount - (cents(line) ?? 0), total);
}

function complete(lines: Line[], total: number, minimum: number, choices: Choice[]) {
  return lines.length >= minimum && remaining(lines, total) === 0
    && new Set(lines.map(line => line.categoryId)).size === lines.length
    && lines.every(line => {
      const amount = cents(line);
      const choice = choices.find(c => c.id === line.categoryId);
      return choice && amount != null && amount > 0 && (choice.limit == null || amount <= choice.limit);
    });
}

function AllocationFields({ title, lines, choices, total, minimum, onChange }: {
  title: string; lines: Line[]; choices: Choice[]; total: number; minimum: number;
  onChange: (lines: Line[]) => void;
}) {
  const left = remaining(lines, total);
  function edit(index: number, values: Partial<Line>) {
    onChange(lines.map((line, i) => i === index ? { ...line, ...values } : line));
  }
  return <fieldset className="activity-allocation-lines">
    <legend>{title}</legend>
    {lines.map((line, index) => <div key={index} className="activity-allocation-line">
      <label>Category {index + 1}
        <select value={line.categoryId} onChange={event => edit(index, { categoryId: event.target.value })}>
          <option value="">Choose category</option>
          {choices.map(choice => <option key={choice.id} value={choice.id}
            disabled={lines.some((other, i) => i !== index && other.categoryId === choice.id)}>
            {choice.name}{choice.limit == null ? '' : ' · available ' + money(Math.max(0, choice.limit))}
          </option>)}
        </select>
      </label>
      <label>Amount {index + 1} (€)
        <input inputMode="decimal" maxLength={16} value={line.amountEuro}
          onChange={event => edit(index, { amountEuro: event.target.value })} />
      </label>
      {lines.length > minimum && <button type="button" onClick={() => onChange(lines.filter((_, i) => i !== index))}>
        Remove line {index + 1}
      </button>}
    </div>)}
    <p aria-live="polite">{!Number.isSafeInteger(left) ? 'Check the allocation amounts.'
      : (left < 0 ? 'Over by ' : 'Left to allocate ') + money(Math.abs(left))}</p>
    <button type="button" disabled={lines.length >= choices.length} onClick={() => onChange([...lines, blank()])}>
      Add category
    </button>
  </fieldset>;
}

function refundChoices(purchase: Line[], refunds: Record<string, Line[]>, categories: Category[], exclude?: string) {
  const others = Object.entries(refunds).filter(([id]) => id !== exclude).flatMap(([, lines]) => lines);
  return purchase.flatMap(line => {
    const category = categories.find(c => c.id === line.categoryId);
    if (!category) return [];
    const used = others.filter(other => other.categoryId === line.categoryId)
      .reduce((total, other) => total + (cents(other) ?? 0), 0);
    return [{ id: category.id, name: categoryLabel(category, categories), limit: (cents(line) ?? 0) - used }];
  });
}

function useSplitDetails(id: string) {
  const [detail, setDetail] = useState<Details>();
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let current = true;
    setDetail(undefined);
    setError('');
    void ledger<Details>(path(id)).then(d => { if (current) setDetail(d); })
      .catch(e => { if (current) setError(e.message); });
    return () => { current = false; };
  }, [id, attempt]);
  return { detail, error, reload: () => setAttempt(value => value + 1) };
}

export function ActivitySplitEditor({ id, categories, onSaved }: {
  id: string; categories: Category[]; onSaved: () => Promise<void>;
}) {
  const { detail, error, reload } = useSplitDetails(id);
  return <section aria-label="Split purchase">
    <h4>Split purchase</h4>
    {error && <><p role="alert">{error}</p><button type="button" onClick={reload}>Reload saved allocations</button></>}
    {!detail && !error && <p role="status">Loading purchase and linked credits…</p>}
    {detail && <PurchaseForm initial={detail} categories={categories} onSaved={onSaved} reload={reload} />}
  </section>;
}

function PurchaseForm({ initial, categories, onSaved, reload }: {
  initial: Details; categories: Category[]; onSaved: () => Promise<void>; reload: () => void;
}) {
  const [detail, setDetail] = useState(initial);
  const { purchase } = detail;
  const [lines, setLines] = useState<Line[]>(() => initial.purchase.allocations.length
    ? toLines(initial.purchase.allocations) : [{ categoryId: initial.purchase.categoryId ?? '', amountEuro: '' }, blank()]);
  const [refunds, setRefunds] = useState<Record<string, Line[]>>(() => refundDrafts(initial));
  const [reason, setReason] = useState('');
  const [fallback, setFallback] = useState(initial.purchase.categoryId ?? '');
  const [clearing, setClearing] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');

  function refundDrafts(d: Details) {
    return Object.fromEntries(d.refunds.map(refund => [
      refund.id, refund.allocations.length ? toLines(refund.allocations) : [blank()],
    ]));
  }
  const purchaseChoices = categories.flatMap(category => {
    const old = purchase.allocations.find(line => line.categoryId === category.id);
    return !category.retired || old
      ? [{ id: category.id, name: categoryLabel(category, categories), limit: category.retired ? old?.amountMinor : undefined }]
      : [];
  });
  const creditChoices = (id: string) => refundChoices(lines, refunds, categories, id);
  const valid = complete(lines, -purchase.amountMinor, 2, purchaseChoices)
    && detail.refunds.every(refund => complete(refunds[refund.id], refund.amountMinor, 1, creditChoices(refund.id)));

  async function save() {
    setBusy(true);
    setError('');
    setMessage('');
    try {
      const next = await ledger<Details>(path(purchase.id), {
        revision: detail.revision, allocationRevision: purchase.allocationRevision,
        allocations: clearing ? [] : lines,
        refunds: clearing ? {} : Object.fromEntries(detail.refunds.flatMap(refund => {
          const prior = toLines(refund.allocations);
          return JSON.stringify(prior) === JSON.stringify(refunds[refund.id]) ? [] : [[refund.id, refunds[refund.id]]];
        })),
        fallbackCategoryId: clearing ? fallback : null, reason,
      }, 'PUT');
      setDetail(next);
      setRefunds(refundDrafts(next));
      setLines(next.purchase.allocations.length ? toLines(next.purchase.allocations)
        : [{ categoryId: next.purchase.categoryId ?? '', amountEuro: '' }, blank()]);
      setFallback(next.purchase.categoryId ?? '');
      setReason('');
      setClearing(false);
      setMessage(clearing ? 'Split removed. Bank activity is unchanged.' : 'Split saved. Bank activity is unchanged.');
      try {
        await onSaved();
      } catch {
        setError('Allocations were saved. Refresh the review to update the queue.');
      }
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Category allocations could not be saved.');
    } finally {
      setBusy(false);
    }
  }

  return <fieldset disabled={busy}>
    <legend>Purchase allocations</legend>
    <p>{purchase.description} · {purchase.date} · {money(purchase.amountMinor)} · {purchase.reference}</p>
    {error && <><p role="alert">{error}</p><button type="button" onClick={reload}>Reload saved allocations</button></>}
    {message && <p role="status">{message}</p>}
    {!clearing && <>
      <AllocationFields title="Split amounts" lines={lines} choices={purchaseChoices} total={-purchase.amountMinor}
        minimum={2} onChange={setLines} />
      {detail.refunds.some(refund => refund.reviewState !== 'CONFIRMED') &&
        <p>Saving these allocations also confirms the provisional linked credits.</p>}
      {detail.refunds.map(refund => <AllocationFields key={refund.id}
        title={refund.description + ' · ' + refund.date + ' · ' + money(refund.amountMinor)}
        total={refund.amountMinor} choices={creditChoices(refund.id)} lines={refunds[refund.id]}
        minimum={1} onChange={next => setRefunds(old => ({ ...old, [refund.id]: next }))} />)}
    </>}
    {purchase.allocations.length > 0 && (clearing ? <>
      <p>The purchase and its {detail.refunds.length} linked credits will use the selected category. Source activity and links stay in place.</p>
      <label>Category after removing split
        <select value={fallback} onChange={event => setFallback(event.target.value)}>
          <option value="">Choose category</option>
          {categories.filter(c => !c.retired || c.id === purchase.categoryId)
            .map(c => <option value={c.id} key={c.id}>{categoryLabel(c, categories)}</option>)}
        </select>
      </label>
      <button type="button" onClick={() => setClearing(false)}>Keep split</button>
    </> : <button type="button" onClick={() => setClearing(true)}>Remove split…</button>)}
    <label>Allocation reason
      <input value={reason} maxLength={200} onChange={event => setReason(event.target.value)} />
    </label>
    <button type="button" disabled={!reason.trim() || (clearing ? !fallback : !valid)} onClick={() => void save()}>
      {clearing ? 'Confirm remove split' : purchase.reviewState === 'CONFIRMED' ? 'Save split' : 'Confirm and save split'}
    </button>
  </fieldset>;
}

export function SplitRefundLink({ purchaseId, credit, creditRevision, type, categories, reason, onSaved }: {
  purchaseId: string; credit: SplitEntry; creditRevision: number; type: string; categories: Category[]; reason: string;
  onSaved: (action: () => Promise<unknown>, message: string) => Promise<void>;
}) {
  const { detail, error, reload } = useSplitDetails(purchaseId);
  const [lines, setLines] = useState<Line[]>([blank()]);
  if (error) return <><p role="alert">{error}</p><button type="button" onClick={reload}>Reload purchase</button></>;
  if (!detail) return <p role="status">Loading remaining purchase allocations…</p>;
  const purchase = detail.purchase;
  if (purchase.accountId !== credit.accountId) return <p>Choose an original purchase in the credit’s account.</p>;
  const existing = Object.fromEntries(detail.refunds.map(refund => [refund.id, toLines(refund.allocations)]));
  const choices = refundChoices(toLines(purchase.allocations), existing, categories);
  const valid = credit.amountMinor > 0 && complete(lines, credit.amountMinor, 1, choices);
  return <>
    <AllocationFields title="Refund or reversal allocations" lines={lines} choices={choices} total={credit.amountMinor}
      minimum={1} onChange={setLines} />
    <button type="button" disabled={!valid || !reason.trim()} onClick={() => void onSaved(
      () => ledger('/review/activity/' + credit.id + '/link', {
        revision: creditRevision, otherId: purchaseId, otherRevision: detail.revision, type, reason,
        otherAllocationRevision: purchase.allocationRevision, allocations: lines,
      }), 'Relationship and allocations saved')}>
      Link allocated credit
    </button>
    <button type="button" onClick={reload}>Reload available amounts</button>
  </>;
}
