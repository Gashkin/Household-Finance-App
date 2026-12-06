export type Ref = { id: string; fingerprint: string };
export type Source = {
  ref: Ref; account: string; date: string; description: string; amountMinor: number;
  kind: 'PURCHASE' | 'RECEIPT' | 'TRANSFER';
};
export type Division = 'EQUAL' | 'CUSTOM';
export type Response = 'PAYER' | 'PENDING' | 'ACCEPTED' | 'DISPUTED' | 'EXTERNAL';
export type Action = 'PROPOSE' | 'REVISE' | 'ACCEPT' | 'DISPUTE' | 'SETTLE' | 'REVERSE' | 'CANCEL';
export type Share = {
  key: string; memberId: string | null; label: string; amountMinor: number;
  response: Response; outstandingMinor: number | null; stale: boolean;
};
export type Settlement = {
  id: string; shareKey: string; amountMinor: number; date: string; note: string | null;
  evidence: 'MANUAL' | 'TRANSFER' | 'RECEIPT' | null; source: Source | null; reversed: boolean; stale: boolean;
};
export type Expense = {
  id: string; revision: number; payerName: string; payer: boolean; title: string; totalMinor: number;
  division: Division; cancelled: boolean; purchaseStale: boolean; purchase: Source | null;
  shares: Share[]; settlements: Settlement[];
  history: { revision: number; at: string; action: Action; reason: string | null; title: string;
    shares: Share[]; settlement: Settlement | null }[];
};
export type Workspace = {
  canPropose: boolean; members: { id: string; label: string }[];
  purchases: Source[]; payments: Source[]; expenses: Expense[];
};
type Pick = { key: string; memberId: string | null; label?: string; amountMinor?: number };
export type ActionInput =
  | { action: 'PROPOSE' | 'REVISE'; title: string; division: Division; shares: Pick[]; purchase?: Ref; note?: string }
  | { action: 'ACCEPT' | 'DISPUTE'; shareKey: string }
  | { action: 'SETTLE'; shareKey: string; amountMinor: number; date?: string; note?: string; receipt?: Ref }
  | { action: 'REVERSE'; settlementId: string; note: string }
  | { action: 'CANCEL'; note: string };

export class SplitError extends Error {
  constructor(public status: number, message: string) { super(message); }
}

async function request(init?: RequestInit): Promise<globalThis.Response> {
  const response = await fetch('/api/shared-expenses', { cache: 'no-store', ...init });
  if (!response.ok) {
    const problem = await response.json().catch(() => ({}));
    throw new SplitError(response.status, problem.error || problem.detail || 'Shared expenses could not be loaded or saved.');
  }
  return response;
}

export async function loadSharedExpenses(): Promise<Workspace> { return (await request()).json(); }

export async function saveSharedExpense(body: ActionInput & { id: string; revision: number; operationId: string }) {
  await request({ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
}
