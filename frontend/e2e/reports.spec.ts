import { readFile } from 'node:fs/promises';
import { test, expect, type APIRequestContext } from '@playwright/test';
import { unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const headers = { 'X-Workspace-Request': '1' };

test.beforeEach(unlockFixture);
test.afterEach(async ({ page }) => {
  await page.request.post('/api/workspace/lock', { headers });
});

async function create(request: APIRequestContext, path: string, data: unknown) {
  const response = await request.post(path, { headers, data });
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.json();
}

test('open a saved pay period, trace spending, download and recover after evidence changes', async ({ page }, info) => {
  const day = info.project.name === 'desktop' ? '2021-08-20' : '2022-08-20';
  const suffix = info.project.name + '-' + Date.now();
  // Keep the reporting records in a named editor's scope so this test does not
  // consume the default owner's account capacity in the shared browser suite.
  const username = 'report-' + suffix;
  const password = 'synthetic-reports-browser-editor';
  const invitation = await create(page.request, '/api/access/invitations', { username });
  await create(page.request, '/api/access/accept', { code: invitation.code, password, accepted: true });
  const users = await (await page.request.get('/api/access/users')).json();
  const editor = users.find((user: { username: string }) => user.username === username);
  const grant = await page.request.put('/api/access/users/' + editor.id, {
    headers, data: { revision: editor.revision, roles: ['EDITOR'], state: 'ACTIVE' },
  });
  expect(grant.ok(), await grant.text()).toBeTruthy();
  const unlock = await page.request.post('/api/workspace/unlock', { headers, data: { username, password } });
  expect(unlock.status()).toBe(204);

  const group = await create(page.request, '/api/ledger/review/categories', {
    name: 'Report household ' + suffix, retired: false, budgetEuro: '0.00', reason: 'Synthetic report group',
  });
  const category = await create(page.request, '/api/ledger/review/categories', {
    name: 'Report groceries ' + suffix, parentId: group.id, retired: false, budgetEuro: '0.00',
    reason: 'Synthetic report category',
  });
  const template = await create(page.request, '/api/ledger/budgets/templates', {
    name: 'Synthetic reporting budget ' + suffix, incomeEuro: '90.00', grouping: 'PAY_DAY', payDay: 20,
    lines: [{ categoryId: category.id, amountEuro: '40.00', accumulate: false }], reason: 'Synthetic pay period',
  });
  const budget = await create(page.request, `/api/ledger/budgets/templates/${template.id}/periods`, {
    revision: template.revision, anchor: day, reason: 'Synthetic report period',
  });
  const account = await create(page.request, '/api/ledger/accounts', {
    name: 'Report cash ' + suffix, kind: 'CASH', openingDate: day, openingEuro: '100.00', source: 'Synthetic statement',
  });
  const accountPath = '/api/ledger/accounts/' + account.id;
  const purchase = 'Reviewed groceries ' + suffix;
  async function addActivity(revision: number, description: string, amountEuro: string) {
    await create(page.request, accountPath + '/activity', {
      revision, row: { reference: description, date: day, description, amountEuro, status: 'BOOKED', kind: 'ACTIVITY' },
      source: 'Synthetic receipt', acknowledgedOverlap: true,
    });
  }
  await addActivity(0, purchase, '-12.34');
  const [entry] = await (await page.request.get(accountPath + '/activity')).json();
  const classification = await page.request.put('/api/ledger/review/activity/' + entry.id, {
    headers, data: { revision: 1, categoryId: category.id, state: 'CONFIRMED', reason: 'Synthetic confirmed category', offerRule: false },
  });
  expect(classification.ok()).toBeTruthy();

  await page.goto('/');
  await openWorkspace(page, 'Reports');
  await expect(page.getByRole('heading', { name: 'Report preview' })).toBeVisible();
  await page.getByLabel('Period type').selectOption('SAVED');
  await page.getByLabel('Saved period').selectOption(budget.id);
  await page.getByLabel('Compare with previous period').check();
  await page.getByRole('button', { name: 'Run report' }).click();
  await expect(page.getByRole('table', { name: 'Budget variance' })).toContainText('27.66 EUR');
  await expect(page.getByText('Comparison withheld', { exact: false })).toBeVisible();
  await page.getByRole('button', { name: `View activity for ${group.name} / ${category.name}` }).click();
  await expect(page.getByRole('heading', { name: 'Source activity' })).toBeFocused();
  await expect(page.getByRole('table', { name: 'Source transactions' })).toContainText(purchase);

  for (const [label, expectedText] of [
    ['Readable report', purchase], ['Activity CSV', purchase], ['Budgets CSV', 'variance_vs_original_minor'],
  ]) {
    const pending = page.waitForEvent('download');
    await page.getByRole('button', { name: label, exact: true }).click();
    const download = await pending;
    expect(download.suggestedFilename()).toContain(day);
    expect(await readFile(await download.path(), 'utf8')).toContain(expectedText);
  }

  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
  await page.screenshot({ path: info.outputPath('reports.png'), fullPage: true });

  await addActivity(2, 'Unreviewed source change ' + suffix, '-1.10');
  await page.getByRole('button', { name: 'Activity CSV' }).click();
  await expect(page.getByRole('alert')).toContainText('Report evidence changed');
  await page.getByRole('button', { name: 'Run report' }).click();
  await expect(page.getByRole('table', { name: 'Source transactions' })).toContainText('Unreviewed source change');
  await page.getByLabel('Activity state').selectOption('Provisional');
  await expect(page.getByRole('table', { name: 'Source transactions' })).not.toContainText(purchase);
});
