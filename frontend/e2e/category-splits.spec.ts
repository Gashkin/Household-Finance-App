import { readFile } from 'node:fs/promises';
import { expect, test, type APIRequestContext } from '@playwright/test';
import { unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const headers = { 'X-Workspace-Request': '1' };

test.beforeEach(unlockFixture);
test.afterEach(async ({ page }) => {
  await page.request.post('/api/workspace/lock', { headers });
});

async function post(request: APIRequestContext, path: string, data: unknown) {
  const response = await request.post(path, { headers, data });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.status() === 204 ? undefined : response.json();
}

test('split a reconciled purchase and trace a later allocated refund to its bank line', async ({ page }, info) => {
  test.setTimeout(90_000);
  const suffix = info.project.name + '-' + Date.now();
  const username = 'split-' + suffix;
  const password = 'synthetic-split-browser-editor';
  const invitation = await post(page.request, '/api/access/invitations', { username });
  await post(page.request, '/api/access/accept', { code: invitation.code, password, accepted: true });
  const users = await (await page.request.get('/api/access/users')).json();
  const user = users.find((item: { username: string }) => item.username === username);
  const grant = await page.request.put('/api/access/users/' + user.id, {
    headers, data: { revision: user.revision, roles: ['EDITOR'], state: 'ACTIVE' },
  });
  expect(grant.ok(), await grant.text()).toBeTruthy();
  await post(page.request, '/api/workspace/unlock', { username, password });

  const day = '2025-01-31', refundDate = '2025-02-01';
  const reason = 'Synthetic checked receipt';
  const groceries = await post(page.request, '/api/ledger/review/categories', {
    name: 'Split groceries', retired: false, budgetEuro: '0.00', reason,
  });
  const household = await post(page.request, '/api/ledger/review/categories', {
    name: 'Split household', retired: false, budgetEuro: '0.00', reason,
  });
  const account = await post(page.request, '/api/ledger/accounts', {
    name: 'Synthetic split account', kind: 'CASH', openingDate: day, openingEuro: '500.00', source: reason,
  });
  const activityPath = '/api/ledger/accounts/' + account.id;
  const purchase = 'Synthetic mixed purchase', refund = 'Synthetic receipt refund';
  async function add(revision: number, reference: string, description: string, date: string, amountEuro: string) {
    await post(page.request, activityPath + '/activity', {
      revision, row: { reference, description, date, amountEuro, status: 'BOOKED', kind: 'ACTIVITY' },
      source: reason, acknowledgedOverlap: true,
    });
  }
  await add(0, 'purchase-ref', purchase, day, '-100.00');
  await post(page.request, activityPath + '/reconcile?asOf=' + day, {
    revision: 1, statementEuro: '400.00', source: reason, commit: true, acceptAdjustment: false,
  });

  await page.goto('/');
  await openWorkspace(page, 'Review & reconcile');
  await page.getByRole('button', { name: 'Review ' + purchase, exact: true }).click();
  await page.getByRole('button', { name: 'Split purchase', exact: true }).click();
  const editor = page.getByRole('region', { name: 'Split purchase' });
  await editor.getByLabel('Category 1').selectOption(groceries.id);
  await editor.getByLabel('Category 2').selectOption(household.id);
  await editor.getByLabel('Amount 1 (€)').fill('65.01');
  await editor.getByLabel('Amount 2 (€)').fill('34.98');
  await editor.getByLabel('Allocation reason').fill(reason);
  await expect(editor.getByText('Left to allocate €0.01')).toBeVisible();
  await expect(editor.getByRole('button', { name: 'Confirm and save split' })).toBeDisabled();
  await editor.getByLabel('Amount 2 (€)').fill('34.99');
  await editor.getByRole('button', { name: 'Confirm and save split' }).click();
  await expect(editor.getByText('Split saved. Bank activity is unchanged.')).toBeVisible();
  const position = await (await page.request.get('/api/ledger?asOf=' + day)).json();
  expect(position.accounts[0]).toMatchObject({ bookedMinor: 40000, reconciled: true, revision: 1 });

  await add(1, 'refund-ref', refund, refundDate, '10.05');
  await page.getByRole('button', { name: 'Refresh review' }).click();
  await page.getByRole('button', { name: 'Review ' + refund, exact: true }).click();
  await page.getByRole('combobox', { name: 'Relationship', exact: true }).selectOption('REFUND');
  const counterpart = page.getByRole('combobox', { name: 'Counterpart / original debit', exact: true });
  const option = counterpart.locator('option').filter({ hasText: purchase });
  await counterpart.selectOption(await option.getAttribute('value') ?? '');
  const credit = page.getByRole('group', { name: 'Refund or reversal allocations' });
  await credit.getByLabel('Category 1').selectOption(household.id);
  await credit.getByLabel('Amount 1 (€)').fill('10.05');
  await page.getByLabel('Review reason / source').fill(reason);
  await page.getByRole('button', { name: 'Link allocated credit' }).click();
  await expect(page.getByText('Relationship and allocations saved')).toBeVisible();

  await page.getByLabel('Through date', { exact: true }).fill(day);
  await page.getByRole('button', { name: 'Review ' + purchase, exact: true }).click();
  await page.getByRole('button', { name: 'Review split', exact: true }).click();
  await expect(editor.getByRole('group', { name: refund, exact: false })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
  await page.screenshot({ path: info.outputPath('category-split.png'), fullPage: true });

  await openWorkspace(page, 'Reports');
  await page.getByLabel('Period type').selectOption('CUSTOM');
  await page.getByLabel('From', { exact: true }).fill(day);
  await page.getByLabel('Through', { exact: true }).fill(refundDate);
  await page.getByRole('button', { name: 'Run report' }).click();
  const sources = page.getByRole('table', { name: 'Source transactions' });
  await expect(sources.getByRole('row').filter({ hasText: purchase })).toHaveCount(1);
  const refundRow = sources.getByRole('row').filter({ hasText: refund });
  await expect(refundRow).toContainText('Split household · -10.05 EUR');
  await expect(refundRow).toContainText('Original reference purchase-ref');
  const pending = page.waitForEvent('download');
  await page.getByRole('button', { name: 'Allocations CSV' }).click();
  const allocationFile = await pending;
  const exported = await readFile(await allocationFile.path(), 'utf8');
  expect(exported).toContain('"Split household",-1005');
  expect(exported).toMatch(/"refund-ref","[^"]+","purchase-ref"/);
});
