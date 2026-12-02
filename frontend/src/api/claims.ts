export const decisions = {
  DRAFT: 'Draft', SUBMITTED: 'Submitted', QUERIED: 'Queried', APPROVED: 'Approved',
  REJECTED: 'Rejected', WITHDRAWN: 'Withdrawn',
} as const;
export const payerTypes = { EMPLOYER: 'Employer', INSURER: 'Insurer', MERCHANT: 'Merchant' } as const;
export const settlements = {
  NEEDS_REVIEW: 'Settlement needs review', UNPAID: 'Unpaid', PARTIALLY_RECEIVED: 'Partially received', FULLY_RECEIVED: 'Fully received',
} as const;

export type EvidenceRef = { id: string; fingerprint: string };
export type Source = EvidenceRef & {
  account: string; date: string; description: string; amountMinor: number; originalId: string | null;
};
export type Allocation = EvidenceRef & { amountMinor: number };
export type ClaimFields = {
  id: string; revision: number; payer: string; payerType: keyof typeof payerTypes;
  manualSource: string | null; submittedMinor: number; approvedMinor: number | null;
  submittedDate: string | null; expectedDate: string | null; decision: keyof typeof decisions;
  planId: string | null; expenses: EvidenceRef[]; receipts: Allocation[];
};
export type Claim = ClaimFields & {
  receivedMinor: number | null; outstandingMinor: number | null; uncertainMinor: number; disallowedMinor: number | null;
  settlement: keyof typeof settlements; stale: boolean;
  history: (Omit<ClaimFields, 'id'> & {
    recordedAt: string; receivedMinor: number | null; expenseCount: number; receiptCount: number;
  })[];
};
export type Workspace = { claims: Claim[]; sources: Source[]; plans: { id: string; title: string }[] };
export class ClaimError extends Error {
  constructor(public status: number, message: string) { super(message); }
}
async function request(path: string, init?: RequestInit): Promise<Response> {
  const response = await fetch('/api/claims' + path, { cache: 'no-store', ...init });
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    throw new ClaimError(response.status, problem.error || problem.detail || 'Claims could not be loaded or saved.');
  }
  return response;
}
export async function saveClaim(body: ClaimFields & { operationId: string }): Promise<void> {
  await request('', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
}
export async function loadClaims(): Promise<Workspace> {
  return (await request('')).json();
}
export type ExpectedClaim = Pick<Claim, 'id' | 'payer' | 'expectedDate' | 'uncertainMinor' | 'stale' | 'decision'>;
export async function loadClaimOutlook(): Promise<ExpectedClaim[]> {
  return (await request('/outlook')).json();
}
