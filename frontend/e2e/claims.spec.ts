import { expect, test, type APIRequestContext } from '@playwright/test';
import { PASSWORD, unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const headers = { 'X-Workspace-Request': '1' };

async function write(request: APIRequestContext, path: string, data: unknown, method = 'POST') {
  const response = await request.fetch(path, { method, headers, data });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.status() === 204 ? undefined : response.json();
}

test.beforeEach(unlockFixture);
test.afterEach(async ({ page, request }) => {
  await page.request.post('/api/workspace/lock', { headers });
  await request.post('/api/workspace/lock', { headers });
});

test('match a reviewed receipt and see only the unpaid reimbursement in cash flow', async ({ page, request }, info) => {
  test.setTimeout(75_000);
  const api = page.request;
  const username = 'claims-' + info.project.name + '-' + Date.now();
  const password = 'synthetic-private-claims-editor';
  const invitation = await write(api, '/api/access/invitations', { username });
  await write(api, '/api/access/accept', { code: invitation.code, password, accepted: true });
  const users = await (await api.get('/api/access/users')).json();
  const editor = users.find((user: { username: string }) => user.username === username);
  await write(api, '/api/access/users/' + editor.id, {
    revision: editor.revision, roles: ['EDITOR'], state: 'ACTIVE',
  }, 'PUT');
  await write(api, '/api/workspace/unlock', { username, password });

  const day = new Date().toISOString().slice(0, 10);
  const due = new Date(Date.now() + 7 * 86400_000).toISOString().slice(0, 10);
  const reason = 'Synthetic confirmed receipt';
  const category = await write(api, '/api/ledger/review/categories', {
    name: 'Synthetic claim activity', retired: false, budgetEuro: '0.00', reason,
  });
  const account = await write(api, '/api/ledger/accounts', {
    name: 'Synthetic claims account', kind: 'CASH', openingDate: day, openingEuro: '500.00', source: reason,
  });
  const activityPath = '/api/ledger/accounts/' + account.id + '/activity';
  const purchase = 'Reviewed expense for a claim', receipt = 'Reviewed insurer payment';
  let revision = account.revision;
  for (const [description, amountEuro] of [[purchase, '-120.00'], [receipt, '50.00']]) {
    const saved = await write(api, activityPath, { revision,
      row: { reference: description, description, date: day, amountEuro, status: 'BOOKED', kind: 'ACTIVITY' },
      source: reason, acknowledgedOverlap: true });
    const entries = await (await api.get(activityPath)).json();
    const entry = entries.find((item: { description: string }) => item.description === description);
    await write(api, '/api/ledger/review/activity/' + entry.id, {
      revision: saved.revision, categoryId: category.id, state: 'CONFIRMED', reason, offerRule: false,
    }, 'PUT');
    revision = saved.revision + 1;
  }
  const bankBefore = await (await api.get('/api/ledger?asOf=' + day)).json();

  await page.goto('/');
  await openWorkspace(page, 'Plan ahead');
  await page.getByRole('link', { name: 'Claims & reimbursements' }).click();
  await page.getByRole('button', { name: 'New claim' }).click();
  await page.getByLabel('Payer', { exact: true }).fill('Synthetic insurer');
  await page.getByRole('combobox', { name: 'Payer type', exact: true }).selectOption('INSURER');
  await page.getByRole('combobox', { name: 'Decision', exact: true }).selectOption('APPROVED');
  await page.getByLabel('Submitted amount (€)').fill('120.00');
  await page.getByLabel('Approved amount (€)').fill('80.00');
  await page.getByLabel('Submission date').fill(day);
  await page.getByLabel('Expected receipt date').fill(due);
  await page.getByRole('checkbox', { name: new RegExp(purchase) }).check();
  await page.getByRole('button', { name: 'Save claim', exact: true }).click();

  const fact = (name: string) => page.locator('dt').filter({ hasText: new RegExp('^' + name + '$') })
    .locator('xpath=following-sibling::dd[1]');
  await expect(fact('Disallowed')).toHaveText('€40.00');
  await expect(fact('Outstanding')).toHaveText('€80.00');
  await page.getByRole('button', { name: 'Edit claim' }).click();
  await page.getByRole('checkbox', { name: new RegExp(receipt) }).check();
  await page.getByLabel('Allocate from ' + receipt + ' (€)').fill('50.00');
  await page.getByRole('button', { name: 'Save claim', exact: true }).click();
  await expect(fact('Received')).toHaveText('€50.00');
  await expect(fact('Outstanding')).toHaveText('€30.00');

  await openWorkspace(page, 'Plan ahead');
  await page.getByRole('button', { name: 'Six-month outlook' }).click();
  await expect(page.getByRole('heading', { name: 'Expected reimbursements' })).toBeVisible();
  const memo = page.getByRole('region', { name: 'Expected reimbursements' });
  await expect(memo.getByRole('listitem')).toContainText('€30.00');
  await memo.getByRole('button', { name: 'Synthetic insurer' }).click();
  await expect(fact('Received')).toHaveText('€50.00');
  await page.getByRole('button', { name: 'Open Financial Plans to create a plan' }).click();
  await expect(page.getByRole('heading', { name: 'Financial plans', exact: true })).toBeVisible();
  expect(await (await api.get('/api/ledger?asOf=' + day)).json()).toEqual(bankBefore);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();

  // The rejection closes the unpaid balance while the existing receipt stays linked.
  await page.getByRole('link', { name: 'Claims & reimbursements' }).click();
  await page.getByRole('button', { name: 'Edit claim' }).click();
  await page.getByRole('combobox', { name: 'Decision', exact: true }).selectOption('REJECTED');
  await page.getByRole('button', { name: 'Save claim', exact: true }).click();
  await expect(fact('Received')).toHaveText('€50.00');
  await expect(fact('Disallowed')).toHaveText('€70.00');
  // Once the receipt loses review eligibility, that €70 figure is no longer verifiable.
  const entries = await (await api.get(activityPath)).json();
  const linked = entries.find((item: { description: string }) => item.description === receipt);
  await write(api, '/api/ledger/review/activity/' + linked.id, {
    revision, categoryId: category.id, state: 'PROVISIONAL', reason: 'Correct receipt classification', offerRule: false,
  }, 'PUT');
  await page.getByRole('button', { name: 'Refresh claims' }).click();
  await expect(page.getByRole('option', { selected: true })).toContainText('Rejected · Settlement needs review');
  for (const label of ['Received', 'Outstanding', 'Disallowed']) {
    await expect(fact(label)).toHaveText('Review evidence');
  }
  await expect(fact('Submitted')).toHaveText('€120.00');
  await expect(page.getByRole('article', { name: 'Claim detail' })).not.toContainText('€70.00');

  // A role change invalidates the old editor session; signing in as a reader
  // must still deny access to both full evidence and claim updates.
  await write(request, '/api/workspace/unlock', { password: PASSWORD });
  const currentUsers = await (await request.get('/api/access/users')).json();
  const current = currentUsers.find((user: { id: string }) => user.id === editor.id);
  await write(request, '/api/access/users/' + editor.id,
    { revision: current.revision, roles: ['READER'], state: 'ACTIVE' }, 'PUT');
  expect((await api.get('/api/claims')).status()).toBe(401);
  await write(api, '/api/workspace/unlock', { username, password });
  expect((await api.get('/api/claims')).status()).toBe(403);
  expect((await api.get('/api/claims/outlook')).status()).toBe(403);
  expect((await api.post('/api/claims', { headers, data: {} })).status()).toBe(403);
});
