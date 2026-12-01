export const amountLabels = {
  regularMinor: 'Regular cash gross',
  bonusMinor: 'Bonus',
  reimbursementMinor: 'Reimbursement',
  deductionsMinor: 'Other deductions',
  employeeMinor: 'Employee pension',
  employerMinor: 'Employer pension',
  netMinor: 'Net pay',
  bikMinor: 'Benefit in kind',
} as const;

export type Field = keyof typeof amountLabels;
export const fields = Object.keys(amountLabels) as Field[];
export type Amounts = Record<Field, number | null>;
export const frequencies: Record<string, string> = {
  WEEKLY: 'Weekly', FORTNIGHTLY: 'Fortnightly', MONTHLY: 'Monthly', OTHER: 'Other',
};
export type Receipt = { id: string; date: string; description: string; amountMinor: number };
export type Slip = {
  id: string; revision: number; job: string; frequency: string; reference: string; date: string;
  regularRun: boolean; layout: string; amounts: Amounts; receiptId: string | null;
  receipt: Receipt | null; bankState: string; varianceMinor: number | null;
  arithmeticVarianceMinor: number | null; baselineDeltaMinor: number | null; hasOriginal: boolean;
};
export type Baseline = {
  job: string; frequency: string; regularMinor: number; slipId: string; date: string; approvedAt: string;
};
export type Workspace = {
  slips: Slip[]; receipts: Receipt[]; baselines: Baseline[]; employeeTotalMinor: number; employerTotalMinor: number;
};
export type LocalTools = { pdf: boolean; ocr: boolean };
export type Extraction = {
  lines: string[]; fields: Record<Field, { label: string | null; minor: number | null; ambiguous: boolean }>;
  notice: string;
};
export type Comparison = {
  capMinor: number; eligibleMinor: number; reliefMinor: number; immediateCostMinor: number;
  estimatedCostMinor: number; formula: string; limitations: string;
};
export type Run = (action: () => Promise<void>) => Promise<void>;
export class PayrollError extends Error {
  constructor(public status: number, message: string) { super(message); }
}
export async function payroll<T>(path = '', method = 'GET', body?: unknown): Promise<T> {
  const multipart = body instanceof FormData;
  const response = await fetch('/api/payroll' + path, {
    method,
    headers: body === undefined || multipart ? undefined : { 'Content-Type': 'application/json' },
    body: multipart ? body as FormData : body === undefined ? undefined : JSON.stringify(body),
  });
  if (!response.ok) {
    const raw = await response.text();
    let message = '';
    try {
      const problem = JSON.parse(raw);
      message = problem.error || problem.detail || '';
    } catch { if (!raw.trimStart().startsWith('<')) message = raw; }
    throw new PayrollError(response.status, message || 'The payroll request could not be completed.');
  }
  return response.status === 204 ? undefined as T : response.json();
}
