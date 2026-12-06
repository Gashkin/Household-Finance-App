import { expect, test, type APIRequestContext, type Page } from '@playwright/test';
import { unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const headers = { 'X-Workspace-Request': '1' };

async function write(request: APIRequestContext, path: string, data: unknown, method = 'POST') {
  const response = await request.fetch(path, { method, headers, data });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.status() === 204 ? undefined : response.json();
}

async function openSplits(page: Page) {
  await page.goto('/');
  await openWorkspace(page, 'Shared expenses');
  await expect(page.getByRole('heading', { name: 'Shared expenses', exact: true })).toBeVisible();
}

test.beforeEach(unlockFixture);
test.afterEach(async ({ page, request }) => {
  await page.request.post('/api/workspace/lock', { headers });
  await request.post('/api/workspace/lock', { headers });
});

test('propose, dispute, revise, accept and reverse a split without sharing the payer ledger', async ({ page, browser }, info) => {
  test.setTimeout(75_000);
  const api = page.request;
  const suffix = info.project.name + '-' + Date.now();
  const username = 'split-reader-' + suffix;
  const payerName = 'split-payer-' + suffix;
  const password = 'synthetic-split-reader-password';
  const payerPassword = 'synthetic-split-editor-password';
  for (const [name, pass] of [[username, password], [payerName, payerPassword]]) {
    const invitation = await write(api, '/api/access/invitations', { username: name });
    await write(api, '/api/access/accept', { code: invitation.code, password: pass, accepted: true });
  }
  const users = await (await api.get('/api/access/users')).json();
  const reader = users.find((user: { username: string }) => user.username === username);
  const payer = users.find((user: { username: string }) => user.username === payerName);
  await write(api, '/api/access/users/' + reader.id, { revision: reader.revision, roles: ['READER'], state: 'ACTIVE' }, 'PUT');
  await write(api, '/api/access/users/' + payer.id, { revision: payer.revision, roles: ['EDITOR'], state: 'ACTIVE' }, 'PUT');
  await write(api, '/api/workspace/unlock', { username: payerName, password: payerPassword });
  const day = new Date().toISOString().slice(0, 10);
  const memo = 'Private synthetic bank merchant ' + username;
  const accountName = 'Private synthetic bank account ' + username;
  const reason = 'Synthetic expense for a household split';
  const category = await write(api, '/api/ledger/review/categories', {
    name: 'Shared expenses ' + username, retired: false, budgetEuro: '0.00', reason,
  });
  const account = await write(api, '/api/ledger/accounts', {
    name: accountName, kind: 'CASH', openingDate: day, openingEuro: '500.00', source: reason,
  });
  const activityPath = '/api/ledger/accounts/' + account.id + '/activity';
  const saved = await write(api, activityPath, { revision: account.revision,
    row: { reference: memo, description: memo, date: day, amountEuro: '-100.01', status: 'BOOKED', kind: 'ACTIVITY' },
    source: reason, acknowledgedOverlap: true });
  const entries = await (await api.get(activityPath)).json();
  const entry = entries.find((item: { description: string }) => item.description === memo);
  await write(api, '/api/ledger/review/activity/' + entry.id, {
    revision: saved.revision, categoryId: category.id, state: 'CONFIRMED', reason, offerRule: false,
  }, 'PUT');
  const ledgerBefore = await (await api.get('/api/ledger?asOf=' + day)).json();

  await openSplits(page);
  await page.getByRole('button', { name: 'New shared expense' }).click();
  const candidates = await (await api.get('/api/shared-expenses')).json();
  await page.getByLabel('Reviewed purchase').selectOption({ value: candidates.purchases.find(
    (source: { description: string }) => source.description === memo).ref.id });
  await page.getByLabel('Title shared with participants').fill('Household dinner');
  await page.getByRole('group', { name: 'Participant 1' }).getByLabel('Person').selectOption(payer.id);
  await page.getByRole('group', { name: 'Participant 2' }).getByLabel('Person').selectOption(reader.id);
  await page.getByRole('button', { name: 'Add participant' }).click();
  const external = page.getByRole('group', { name: 'Participant 3' });
  await external.getByLabel('Person').selectOption('external');
  await external.getByLabel('External label').fill('Private external guest');
  await expect(external.getByText('€33.33')).toBeVisible();
  await page.getByRole('button', { name: 'Save proposal' }).click();
  await expect(page.getByRole('status')).toContainText('Proposal created');
  await expect(page.getByRole('region', { name: username, exact: true })).toContainText('€33.34');

  const readerContext = await browser.newContext({
    baseURL: 'http://127.0.0.1:4173', viewport: page.viewportSize() ?? undefined, isMobile: info.project.use.isMobile,
  });
  try {
    await write(readerContext.request, '/api/workspace/unlock', { username, password });
    const member = await readerContext.newPage();
    await openSplits(member);
    const detail = member.getByRole('article', { name: 'Shared expense detail' });
    await expect(detail).toContainText('Household dinner');
    await expect(detail).toContainText('€33.34');
    await expect(detail).not.toContainText(accountName);
    await expect(detail).not.toContainText('Private external guest');
    await expect(member.getByRole('button', { name: 'New shared expense' })).toHaveCount(0);
    const projected = await (await readerContext.request.get('/api/shared-expenses')).text();
    expect(projected).not.toContain(account.id);
    expect(projected).not.toContain(entry.id);
    expect(projected).not.toContain(memo);
    expect((await readerContext.request.get(activityPath)).ok()).toBeFalsy();

    await member.getByRole('button', { name: 'Dispute share' }).click();
    await expect(detail).toContainText('Disputed');
    await page.getByRole('button', { name: 'Refresh shared expenses' }).click();
    await expect(page.getByRole('region', { name: username, exact: true })).toContainText('Disputed');
    await page.getByRole('button', { name: 'Revise shares' }).click();
    await page.getByLabel('Split method').selectOption('CUSTOM');
    await page.getByLabel('Revision reason').fill('Private correction reason');
    for (const [index, amount] of ['30.01','40.00','30.00'].entries())
      await page.getByRole('group', { name: 'Participant ' + (index + 1) }).getByLabel('Share amount (€)').fill(amount);
    await page.getByRole('button', { name: 'Save revised shares' }).click();
    await expect(page.getByRole('status')).toContainText('Shares revised');
    await member.getByRole('button', { name: 'Refresh shared expenses' }).click();
    await expect(detail).toContainText('Proposed');
    await member.getByText('Expense history', { exact: true }).click();
    await expect(detail).not.toContainText('Private correction reason');
    await member.getByRole('button', { name: 'Accept share' }).click();
    await expect(detail).toContainText('Agreed');

    await page.getByRole('button', { name: 'Refresh shared expenses' }).click();
    await expect(page.getByRole('region', { name: username, exact: true })).toContainText('Agreed');
    await page.getByRole('button', { name: 'Record payment from ' + username }).click();
    await page.getByLabel('Payment amount (€)').fill('10.00');
    await page.getByLabel('Payment date').fill(day);
    await page.getByLabel('Evidence note').fill('Private synthetic payment reference');
    await page.getByRole('button', { name: 'Save payment' }).click();
    await expect(page.getByRole('region', { name: username, exact: true })).toContainText('€30.00');
    await member.getByRole('button', { name: 'Refresh shared expenses' }).click();
    await expect(detail).toContainText('€30.00');
    await expect(detail).not.toContainText('Private synthetic payment reference');
    await page.getByRole('button', { name: 'Reverse payment' }).click();
    await page.getByLabel('Reason').fill('Payment entered against wrong expense');
    await page.getByRole('button', { name: 'Reverse payment' }).click();
    await expect(page.getByRole('status')).toContainText('Payment reversed');
    await expect(page.getByRole('region', { name: username, exact: true })).toContainText('Reversed');
    expect(await (await api.get('/api/ledger?asOf=' + day)).json()).toEqual(ledgerBefore);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
  } finally {
    await readerContext.request.post('/api/workspace/lock', { headers });
    await readerContext.close();
  }
});
