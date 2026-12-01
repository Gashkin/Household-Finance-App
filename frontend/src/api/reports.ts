export type Scope = 'OWNED' | 'SHARED';
export type PeriodKind = 'CALENDAR' | 'CUSTOM' | 'SAVED';
export type Dataset = 'REPORT' | 'ACCOUNTS' | 'ACTIVITY' | 'ALLOCATIONS' | 'BUDGETS' | 'RECURRING';

export type Range = { from: string; to: string };
export type Filter = {
  scope: Scope; kind: PeriodKind; month: string; from: string; to: string;
  budgetId: string; compare: boolean;
};
export type Options = {
  today: string; suggestedScope: Scope; savedPeriods: (Range & { id: string })[];
};
export type Observed = {
  range: Range | null; accountCount: number; unresolved: number; reconciledCoverage: boolean;
  rows: number; spentMinor: number | null; incomeMinor: number | null;
};
type Account = {
  id: string; name: string; kind: string; opened: string; balanceMinor: number;
  pendingDebitMinor: number; reconciledThrough: string | null; provenance: string;
};
type Activity = {
  id: string | null; account: string; date: string; description: string | null; amountMinor: number;
  state: string; source: string | null; categoryKey: string | null; categoryLabel: string | null; issue: string | null;
  spendMinor: number | null; incomeMinor: number | null; reference: string | null; originalReference: string | null;
  allocations: { categoryKey: string; categoryLabel: string; spendMinor: number }[];
};
export type Category = {
  key: string; group: string; category: string; subcategory: string; spendMinor: number;
};
type Budget = {
  actualsThrough: string | null; revision: number; plannedIncomeMinor: number; allocatedMinor: number;
  actualMinor: number | null; unresolved: number; warnings: string[];
  rows: { categoryId: string; name: string; originalMinor: number; allocatedMinor: number;
    rolloverMinor: number; actualMinor: number | null; varianceMinor: number | null; remainingMinor: number | null }[];
};
type Commitment = {
  name: string; dueDate: string; paymentDate: string | null; direction: string; state: string;
  certainty: string; amountType: string; amountMinor: number; matchedMinor: number | null;
  warnings: string[];
};
type Savings = {
  asOf: string; reservedMinor: number; warnings: string[];
  goals: { name: string; dueDate: string; reservedMinor: number; gapMinor: number }[];
};
type Section<T> = { message: string | null; data: T | null };
export type Report = {
  version: string; currency: string; asOf: string; scope: Scope; periodKind: PeriodKind;
  selected: Range; actuals: Observed;
  comparison: { previous: Observed | null; spendingChangeMinor: number | null;
    incomeChangeMinor: number | null; note: string } | null;
  accounts: Account[]; activity: Activity[]; categories: Category[];
  groups: { key: string; name: string; spendMinor: number }[];
  budget: Section<Budget>; commitments: Section<Commitment[]>; savings: Section<Savings>;
  warnings: string[]; definitions: string[];
};
export type Preview = { report: Report; fingerprint: string };

export const scopeLabel: Record<Scope, string> = { OWNED: 'My records', SHARED: 'Shared accounts' };

function query(f: Filter) {
  const values = new URLSearchParams({ scope: f.scope, kind: f.kind, compare: String(f.compare) });
  if (f.kind === 'CALENDAR') values.set('month', f.month);
  if (f.kind === 'CUSTOM') {
    values.set('from', f.from);
    values.set('to', f.to);
  }
  if (f.kind === 'SAVED') values.set('budgetId', f.budgetId);
  return values;
}

async function request(path: string, signal?: AbortSignal) {
  const response = await fetch('/api/reports' + path, { signal, cache: 'no-store' });
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    throw new Error(error?.error ?? 'Report unavailable. Check your access and try again.');
  }
  return response;
}

export async function reportOptions(signal: AbortSignal): Promise<Options> {
  return (await request('/options', signal)).json();
}

export async function previewReport(filter: Filter, signal?: AbortSignal): Promise<Preview> {
  return (await request('?' + query(filter), signal)).json();
}

export async function downloadReport(filter: Filter, fingerprint: string, dataset: Dataset, from: string) {
  const values = query(filter);
  values.set('fingerprint', fingerprint);
  values.set('dataset', dataset);
  const response = await request('/download?' + values);
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = `household-${dataset.toLowerCase()}-${from}.${dataset === 'REPORT' ? 'txt' : 'csv'}`;
  document.body.append(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}
