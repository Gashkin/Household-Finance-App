import { test, expect, type APIResponse, type Page } from '@playwright/test';
import { dateInputOffset } from '../src/domain/dates';
import { PASSWORD, unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const risksPath = '/workspaces/overview/risks';
test.use({ extraHTTPHeaders: { 'X-Workspace-Request': '1' } });

test.afterEach(async ({ request, page }) => {
  await page.request.post('/api/workspace/lock');
  await request.post('/api/workspace/lock');
});

async function checked(response: APIResponse) {
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.status() === 204 ? undefined : response.json();
}

async function fits(page: Page) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
}

test('inspect, quiet and recheck a private shortfall, then lose editing and reading rights', async ({ page, request }, info) => {
  test.setTimeout(90_000);
  // Reuse one synthetic identity across the serial desktop/mobile suite to stay within the household limit.
  const username = 'synthetic-risk-inbox';
  const password = 'synthetic-unique-risk-password';
  await checked(await request.post('/api/workspace/unlock', { data: { password: PASSWORD } }));
  async function user() {
    const users = await checked(await request.get('/api/access/users'));
    return users.find((u: { username: string }) => u.username === username);
  }
  if (!await user()) {
    const invitation = await checked(await request.post('/api/access/invitations', { data: { username } }));
    await checked(await request.post('/api/access/accept', { data: { code: invitation.code, password, accepted: true } }));
  }
  async function grant(roles: string[], state = 'ACTIVE') {
    const { id, revision } = await user();
    await checked(await request.put('/api/access/users/' + id, { data: { revision, roles, state } }));
  }
  async function signIn() {
    await checked(await page.request.post('/api/workspace/unlock', { data: { username, password } }));
  }

  await grant(['EDITOR']);
  await signIn();
  const api = page.request;
  const saved = await checked(await api.get('/api/risks'));
  const day = saved.today;
  const name = 'Synthetic cash ' + info.project.name;
  const source = 'Synthetic bank statement';
  let account = await checked(await api.post('/api/ledger/accounts', { data: {
    name, kind: 'CASH', openingDate: day, openingEuro: '10.00', source,
  } }));
  const accountPath = '/api/ledger/accounts/' + account.id;
  async function correct(openingEuro: string) {
    account = await checked(await api.put(accountPath + '/opening', { data: {
      revision: account.revision, openingDate: day, openingEuro, source,
    } }));
  }
  const audit = () => api.get(accountPath + '/history').then(checked);
  const cash = page.getByRole('article', { name: /Cash falls below zero/ });
  const main = page.getByRole('main');
  const button = (name: string) => main.getByRole('button', { name, exact: true });
  try {
    const initialAudit = await audit();
    await page.goto('/');
    await main.getByRole('link', { name: 'Check upcoming shortfalls and money risks' }).press('Enter');
    await expect(page).toHaveURL(new RegExp(risksPath + '$'));
    await expect(button('Open (1)')).toHaveAttribute('aria-pressed', 'true');
    await main.getByText('Risk emails · Off').press('Enter');
    await expect(main.getByText(/Email delivery is unavailable/)).toBeVisible();
    await expect(button('Enable risk emails')).toHaveCount(0);

    await main.getByText('Horizon and buffer').press('Enter');
    const horizon = main.getByLabel('Days ahead (1–90)');
    await horizon.fill('91');
    await button('Save risk settings').click();
    await expect(horizon).toBeFocused();
    expect((await checked(await api.get('/api/risks'))).horizonDays).toBe(saved.horizonDays);
    await horizon.fill('14');
    await main.getByLabel('Buffer per account (€)').fill('25.00');
    await button('Save risk settings').click();
    const buffer = main.getByRole('article', { name: /Cash falls below your buffer/ });
    await expect(buffer).toContainText('€15.00');
    await expect(button('Open (2)')).toBeVisible();
    await expect(main.getByRole('status')).toBeFocused();
    expect(await audit()).toEqual(initialAudit);

    // Changed source between read and decision. The failed write must not hide the new shortfall.
    await correct('-42.37');
    const correctedAudit = await audit();
    await buffer.getByRole('button', { name: 'Acknowledge', exact: true }).press('Enter');
    await expect(main.getByRole('alert')).toContainText('Money risks changed');
    await expect(main.getByText(name)).toHaveCount(0);
    await button('Reload inbox').press('Enter');
    await cash.getByText('Calculation and evidence').press('Enter');
    await expect(cash).toContainText('pending debits €0.00');
    await expect(cash).toContainText('-€42.37');
    await expect(cash).toContainText('€67.37');
    await expect(cash.getByRole('link', { name: 'Plan ahead' })).toBeVisible();
    await fits(page);
    await page.screenshot({ path: info.outputPath('money-risks.png'), fullPage: true });

    await cash.getByRole('button', { name: 'Snooze', exact: true }).press('Enter');
    await cash.getByLabel('Snooze until').fill(day);
    await button('Confirm snooze').click();
    await expect(cash.getByLabel('Snooze until')).toBeFocused();
    await cash.getByLabel('Snooze until').fill(dateInputOffset(day, 2));
    await fits(page);
    await button('Confirm snooze').press('Enter');
    await expect(button('Acknowledged & snoozed (1)')).toBeVisible();
    await page.reload();
    await button('Acknowledged & snoozed (1)').press('Enter');
    await expect(cash).toContainText('Snoozed until');
    await button('Reopen').click();
    await button('Open (2)').click();
    await cash.getByRole('button', { name: 'Acknowledge', exact: true }).click();
    await expect(button('Open (1)')).toBeVisible();
    expect(await audit()).toEqual(correctedAudit);
    await correct('-30.00');
    await button('Refresh risks').click();
    await expect(cash).toContainText('-€30.00');
    await expect(button('Acknowledged & snoozed (0)')).toBeVisible();
    await cash.getByRole('link', { name: 'Plan ahead' }).press('Enter');
    await expect(page.getByRole('heading', { name: 'Plan ahead · Bills and cash flow' })).toBeVisible();
    await openWorkspace(page, 'Money risks');
    await expect(cash).toBeVisible();

    await correct('100.00');
    await button('Refresh risks').click();
    await expect(button('Open (1)')).toBeVisible();
    await expect(cash).toHaveCount(0);
    await button('History').click();
    await expect(main.getByText('Resolved', { exact: true }).first()).toBeVisible();
    await expect(main.getByText('Acknowledged', { exact: true }).first()).toBeVisible();
    await expect(main.getByText(name)).toHaveCount(0);
    await fits(page);

    await grant(['READER']);
    await button('Refresh risks').click();
    await expect(page.getByRole('button', { name: 'Unlock workspace' })).toBeVisible();
    await signIn();
    await page.reload();
    await expect(main.getByText(/Read-only access/)).toBeVisible();
    await expect(main.getByText(name)).toBeVisible();
    await expect(main.getByRole('link')).toHaveCount(0);
    await expect(button('Acknowledge')).toHaveCount(0);
    await expect(main.getByText('Horizon and buffer')).toHaveCount(0);
    await expect(main.getByText(/Risk emails/)).toHaveCount(0);
    const read = await checked(await api.get('/api/risks'));
    expect((await api.put('/api/risks/settings', { data: { revision: read.revision, horizonDays: 60, bufferEuro: '0' } })).status()).toBe(403);
    expect(await checked(await api.get('/api/risks'))).toEqual(read);
    await grant([]);
    await button('Refresh risks').click();
    await expect(page.getByRole('button', { name: 'Unlock workspace' })).toBeVisible();
    await expect(page.getByText(name)).toHaveCount(0);
  } finally {
    // Delete just the unused opening-only fixture. Restore risk settings, then revoke all test sessions.
    try {
      await grant(['EDITOR']);
      await signIn();
      await checked(await api.delete(accountPath, { data: { revision: account.revision, reason: 'End synthetic risk test' } }));
      const { revision } = await checked(await api.get('/api/risks'));
      await checked(await api.put('/api/risks/settings', { data: {
        revision, horizonDays: saved.horizonDays, bufferEuro: (saved.bufferMinor / 100).toFixed(2),
      } }));
      expect((await checked(await api.get('/api/risks'))).hasAccounts).toBe(false);
    } finally {
      await grant([], 'DISABLED');
    }
  }
});

test('recover from failed reads and unknown saves, keep overdue evidence visible on an incomplete forecast', async ({ page, request }, info) => {
  await unlockFixture({ page, request });
  const label = 'Synthetic' + 'x'.repeat(70);
  const current = {
    revision: 1, today: '2026-12-12', end: '2027-01-11', horizonDays: 30, bufferMinor: 0,
    hasAccounts: true, history: [], problem: 'Review the changed match.', email: null,
    items: [{ id: 'card', state: 'OPEN', until: null, risk: {
      kind: 'CARD', date: '2026-12-10', title: 'Unlinked card minimum', account: label,
      lowMinor: null, gapMinor: null, links: ['debts', 'review'], details: ['Coverage unknown until the projection is repaired.'],
    } }],
  };
  let readFailure = 503;
  let reads = 0;
  const revocations: string[] = [];
  await page.route('**/api/risks', route => {
    reads++;
    return readFailure ? route.fulfill({ status: readFailure }) : route.fulfill({ json: current });
  });
  await page.route('**/api/risks/email', route => {
    revocations.push(route.request().method());
    return route.fulfill({ status: revocations.length === 1 ? 503 : 204 });
  });
  await page.route('**/api/risks/decision', route => route.abort());
  await page.goto(risksPath);
  const main = page.getByRole('main');
  await expect(main.getByRole('alert')).toContainText('could not be loaded');
  const disable = main.getByRole('button', { name: 'Disable risk emails' });
  const initialReads = reads;
  await expect(main.getByRole('button', { name: 'Enable risk emails' })).toHaveCount(0);
  await disable.press('Enter');
  await expect(main.getByRole('alert')).toContainText('Could not confirm that risk emails are disabled');
  await disable.press('Enter');
  await expect(main.getByRole('status')).toContainText('Risk emails disabled.');
  await expect(disable).toHaveCount(0);
  expect(revocations).toEqual(['DELETE', 'DELETE']);
  expect(reads).toBe(initialReads);
  readFailure = 0;
  await main.getByRole('button', { name: 'Reload inbox' }).press('Enter');
  await expect(main.getByRole('alert')).toContainText('Incomplete outlook');
  await expect(main.getByRole('link', { name: 'Check matches in Plan ahead' })).toBeVisible();
  await main.getByText('Calculation and evidence').press('Enter');
  await expect(main.getByText(/Coverage unknown/)).toBeVisible();
  await expect(main.getByText('Lowest cash')).toHaveCount(0);
  await expect(main.getByRole('link', { name: 'Cards, loans & mortgages' })).toBeVisible();
  await expect(main.getByRole('link', { name: 'Review & reconcile' })).toBeVisible();
  if (info.project.name === 'mobile') await page.setViewportSize({ width: 320, height: 680 });
  await fits(page);
  await main.getByRole('button', { name: 'Acknowledge', exact: true }).click();
  await expect(main.getByRole('alert')).toContainText('could not be confirmed');
  await expect(main.getByText(label)).toHaveCount(0);
  await expect(disable).toBeVisible();
  await expect(main.getByRole('button', { name: 'Enable risk emails' })).toHaveCount(0);
  await main.getByRole('button', { name: 'Reload inbox' }).click();
  await expect(main.getByRole('button', { name: 'Open (1)' })).toBeVisible();
  readFailure = 403;
  await main.getByRole('button', { name: 'Refresh risks' }).click();
  await expect(main.getByRole('alert')).toContainText('current access');
  await expect(disable).toHaveCount(0);
});

test('verify via contract settings and opt in separately for a specific risk email destination', async ({ page, request }) => {
  await unlockFixture({ page, request });
  // Browser-only mail transport. No external email is sent.
  const address = 'synthetic-risk@example.test';
  const contract = { configured: true, verified: false, address: '', enabled: false, deliveries: [] };
  const email = { configured: true, verified: false, address: '', enabled: false, status: 'Risk emails are off.' };
  const current = {
    revision: 4, today: '2026-12-12', end: '2027-01-11', horizonDays: 30, bufferMinor: 0,
    hasAccounts: false, history: [], items: [], problem: null, email,
  };
  const writes: unknown[] = [];
  await page.route('**/api/contracts/reminders**', async route => {
    const req = route.request();
    if (req.method() === 'GET') return route.fulfill({ json: contract });
    if (req.url().endsWith('/verification')) contract.address = req.postDataJSON().address;
    if (req.url().endsWith('/verify')) {
      contract.verified = email.verified = true;
      email.address = contract.address;
    }
    await route.fulfill({ status: 204 });
  });
  await page.route('**/api/risks', route => route.fulfill({ json: current }));
  await page.route('**/api/risks/email', route => {
    const change = route.request().postDataJSON();
    writes.push(change);
    current.revision++;
    email.enabled = change.enabled;
    email.status = change.enabled ? 'Risk emails are on.' : 'Risk emails are off.';
    return route.fulfill({ json: current });
  });
  const main = page.getByRole('main');
  await page.goto(risksPath);
  await expect(main.getByText(/No accounts of your own/)).toBeVisible();
  await main.getByText('Risk emails · Off').click();
  await expect(main.getByRole('button', { name: 'Enable risk emails' })).toHaveCount(0);
  await main.getByRole('link', { name: 'Verify an email address' }).click();
  await main.getByLabel('Email address', { exact: true }).fill(address);
  await main.getByRole('button', { name: 'Send verification code' }).click();
  await main.getByLabel('Verification code', { exact: true }).fill('12345678');
  await main.getByRole('button', { name: 'Verify email' }).click();
  await expect(main.getByText(/Verified address/)).toBeVisible();
  await main.getByRole('link', { name: 'Money risks', exact: true }).click();
  await main.getByText('Risk emails · Off').click();
  await expect(main.getByText(address, { exact: true })).toBeVisible();
  expect(writes).toEqual([]);
  await main.getByRole('button', { name: 'Enable risk emails' }).click();
  await expect(main.getByText('Risk emails · On')).toBeVisible();
  await main.getByRole('button', { name: 'Disable risk emails' }).click();
  await expect(main.getByText('Risk emails · Off')).toBeVisible();
  expect(writes).toEqual([{ revision: 4, enabled: true, destination: address }, { revision: 5, enabled: false }]);
  expect(contract.enabled).toBe(false);
  await fits(page);
});
