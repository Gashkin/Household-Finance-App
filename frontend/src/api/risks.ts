export type RiskKind = 'CASH' | 'BUFFER' | 'CARD' | 'EVIDENCE';

export type RiskItem = {
  id: string;
  state: 'OPEN' | 'ACKNOWLEDGED' | 'SNOOZED';
  until: string | null;
  risk: {
    kind: RiskKind;
    title: string;
    account: string;
    date: string;
    lowMinor: number | null;
    gapMinor: number | null;
    details: string[];
    links: string[];
  };
};

export type RiskInbox = {
  revision: number;
  today: string;
  end: string;
  horizonDays: number;
  bufferMinor: number;
  hasAccounts: boolean;
  problem: string | null;
  items: RiskItem[];
  history: {
    id: string;
    kind: RiskKind;
    date: string;
    event: 'OPENED' | 'CHANGED' | 'ACKNOWLEDGED' | 'SNOOZED' | 'REOPENED' | 'RESOLVED';
    at: string;
    until: string | null;
  }[];
  email: { configured: boolean; verified: boolean; address: string; enabled: boolean; status: string } | null;
};

export type RiskChange =
  | { path: 'settings'; horizonDays: number; bufferEuro: string }
  | { path: 'decision'; id: string; action: 'ACKNOWLEDGE' | 'REOPEN' }
  | { path: 'decision'; id: string; action: 'SNOOZE'; until: string }
  | { path: 'email'; enabled: true; destination: string }
  | { path: 'email'; enabled: false };

export class RiskError extends Error {
  readonly status: number;
  constructor(status: number) {
    super('Money risks request failed');
    this.status = status;
  }
}

async function request(path: string, init: RequestInit): Promise<RiskInbox> {
  const response = await fetch('/api/risks' + path, { ...init, cache: 'no-store' });
  if (!response.ok) throw new RiskError(response.status);
  return response.json();
}

export function loadRisks(signal: AbortSignal) {
  return request('', { signal });
}

// Revocation must work even when the inbox cannot be calculated or its revision is unknown.
export async function disableRiskEmails() {
  const response = await fetch('/api/risks/email', { method: 'DELETE', cache: 'no-store' });
  if (response.status !== 204) throw new RiskError(response.status);
}

export function updateRisks(revision: number, { path, ...change }: RiskChange) {
  return request('/' + path, {
    method: path === 'decision' ? 'POST' : 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ revision, ...change }),
  });
}
