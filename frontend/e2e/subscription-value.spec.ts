import { expect, test } from '@playwright/test';
import { BACKEND_URL, unlockFixture } from './workspace-helper';

const headers = { 'X-Workspace-Request': '1' };
test.beforeEach(unlockFixture);
test.afterEach(async ({ request }) => { await request.post(BACKEND_URL + '/api/workspace/lock', { headers }); });

test('compare subscription choices without provider action, save and reload dated usage', async ({ page }, info) => {
  const { today } = await (await page.request.get(BACKEND_URL + '/api/contracts/alerts')).json();
  const unknown = { certainty: 'UNKNOWN', date: null, source: null, note: null };
  const name = 'Synthetic value ' + info.project.name + Date.now();
  const response = await page.request.post(BACKEND_URL + '/api/contracts', { headers, data: {
    requestId: crypto.randomUUID().replaceAll('-', ''), name, kind: 'SUBSCRIPTION', assessment: null,
    terms: { provider: 'Synthetic service', plan: 'Synthetic plan', type: 'ROLLING', start: today, reviewEnabled: true,
      termEnd: unknown, notice: unknown, promotion: unknown, priceChange: unknown,
      nextCharge: { certainty: 'VERIFIED', date: today, source: 'Synthetic schedule', note: null },
      reviewTarget: today, reviewSource: 'Synthetic agreement', reviewNote: null, frequency: 'MONTHLY',
      promotionalPrice: null, standardPrice: { amount: '12.00', currency: 'EUR', effectiveFrom: today }, exitFee: null,
      noticeTerms: null, references: null },
  } });
  expect(response.status()).toBe(201); const detail = await response.json();
  const accountName = 'Synthetic subscription value evidence';
  const ledger = await (await page.request.get(BACKEND_URL + '/api/ledger?asOf=' + today)).json();
  let cash = ledger.accounts.find((account: { name: string }) => account.name === accountName);
  if (!cash) {
    const cashResponse = await page.request.post(BACKEND_URL + '/api/ledger/accounts', { headers, data: {
      name: accountName, kind: 'CASH', openingDate: today, openingEuro: '100.00', source: 'Synthetic statement',
    } });
    expect(cashResponse.ok(), await cashResponse.text()).toBeTruthy(); cash = await cashResponse.json();
  }
  if (cash.reconciledDate && cash.reconciledDate >= today) {
    const reopened = await page.request.post(BACKEND_URL + '/api/ledger/accounts/' + cash.id + '/reopen', { headers,
      data: { revision: cash.revision, reason: 'Synthetic subscription fixture adds a new reviewed receipt' } });
    expect(reopened.ok(), await reopened.text()).toBeTruthy();
    const refreshed = await (await page.request.get(BACKEND_URL + '/api/ledger?asOf=' + today)).json();
    cash = refreshed.accounts.find((account: { id: string }) => account.id === cash.id);
  }
  const categoryResponse = await page.request.post(BACKEND_URL + '/api/ledger/review/categories', { headers, data: {
    revision: null, name: 'Synthetic value category ' + name, parentId: null, retired: false, budgetEuro: '0.00', mergeInto: null, reason: 'Synthetic source',
  } });
  expect(categoryResponse.ok()).toBeTruthy(); const category = await categoryResponse.json();
  const activityResponse = await page.request.post(BACKEND_URL + '/api/ledger/accounts/' + cash.id + '/activity', { headers, data: {
    revision: cash.revision, row: { reference: 'value-' + name, date: today, description: 'Synthetic value charge ' + name, amountEuro: '-12.00', status: 'BOOKED', kind: 'ACTIVITY' },
    source: 'Synthetic receipt', acknowledgedOverlap: true,
  } });
  expect(activityResponse.ok(), await activityResponse.text()).toBeTruthy();
  const queue = await (await page.request.get(BACKEND_URL + '/api/ledger/review/queue?account=' + cash.id + '&from=' + today + '&to=' + today)).json();
  const item = queue.find((row: { entry: { reference: string } }) => row.entry.reference === 'value-' + name);
  expect(item).toBeTruthy();
  expect((await page.request.put(BACKEND_URL + '/api/ledger/review/activity/' + item.entry.id, { headers, data: {
    revision: item.revision, categoryId: category.id, state: 'CONFIRMED', reason: 'Synthetic confirmed receipt', offerRule: false,
  } })).ok()).toBeTruthy();
  const path = '/workspaces/planning/contracts?contract=' + detail.summary.id;
  await page.goto(path);
  const panel = page.getByRole('region', { name: 'Subscription cost and value' });
  await expect(panel.getByText('144.00 EUR', { exact: true })).toBeVisible();
  await panel.getByLabel('Assumed change date').fill(today);
  await panel.getByLabel('Alternative price', { exact: true }).fill('6.00');
  await panel.getByLabel('Assumed exit or change fee', { exact: true }).fill('0.00');
  await panel.getByLabel('Scenario assumptions and sources').fill('Synthetic advertised plan; effective date and zero fee assumed.');
  await panel.getByLabel('Reported uses in this exact spend period').fill('4');
  await panel.getByLabel('Recorded spend from').fill(new Date(Date.parse(today) - 31 * 86400000).toISOString().slice(0, 10));
  await expect(panel.getByLabel('Reported uses in this exact spend period')).toHaveValue('');
  await panel.getByLabel('Reported uses in this exact spend period').fill('4');
  await panel.getByLabel('Usage count source or note').fill('Synthetic dated usage diary');
  await panel.getByRole('button', { name: 'Recalculate cost and value' }).click();
  await expect(panel.getByText('No charge evidence selected. Actual spend is unavailable.')).toBeVisible();
  await expect(panel.getByRole('row').filter({ has: page.getByRole('rowheader', { name: 'DOWNGRADE', exact: true }) })).toContainText('EUR');
  const unchanged = await (await page.request.get(BACKEND_URL + '/api/contracts/' + detail.summary.id)).json();
  expect(unchanged).toEqual(detail);
  await panel.getByLabel('Evidence account').selectOption(cash.id);
  await panel.getByLabel('Filter charge description').fill(name);
  await panel.getByRole('button', { name: 'Select displayed evidence' }).click();
  await panel.getByRole('button', { name: 'Recalculate cost and value' }).click();
  await expect(panel.getByText('3.00 EUR', { exact: true })).toBeVisible();
  await panel.getByRole('button', { name: 'Save analysis inputs' }).click();
  await expect(panel.getByLabel('Usage count source or note')).toHaveValue('Synthetic dated usage diary');
  await page.reload();
  await expect(panel.getByLabel('Reported uses in this exact spend period')).toHaveValue('4');
  await panel.getByLabel('Alternative price', { exact: true }).fill('7.00');
  await panel.getByRole('button', { name: 'Recalculate cost and value' }).click();
  await panel.getByLabel('Reviewed comparison').selectOption('DOWNGRADE');
  await panel.getByLabel('Lifecycle decision').selectOption('RENEW');
  await panel.getByRole('button', { name: 'Record reviewed comparison decision' }).click();
  await expect(page.getByText(/Decision: Renew/)).toBeVisible();
  await expect(page.getByRole('button', { name: 'Continue with provider', exact: true })).toBeVisible();
  const current = await (await page.request.get(BACKEND_URL + '/api/contracts/' + detail.summary.id)).json();
  expect(current.terms[0].term.attempts).toEqual([]); expect(current.terms[0].term.confirmation).toBeNull();
  const compared = current.terms[0].term.decisions.at(-1).comparison;
  expect(compared.changeDate).toBe(today); expect(compared.alternative.amount).toBe('7.00');
  expect(compared.alternativeFrequency).toBe('MONTHLY'); expect(compared.fee.amount).toBe('0.00');
  expect(compared).not.toHaveProperty('uses'); expect(compared).not.toHaveProperty('transactionIds');
  const savedAnalysis = await (await page.request.get(BACKEND_URL + '/api/contracts/' + detail.summary.id + '/analysis')).json();
  expect(savedAnalysis.input.alternative.amount).toBe('6.00');
  await page.getByText('Reviewed comparison assumptions', { exact: true }).click();
  await expect(page.getByText(/Alternative: 7.00 EUR/)).toBeVisible();
  await page.screenshot({ path: info.outputPath('subscription-value.png'), fullPage: true });
  const viewport = page.viewportSize()!.width;
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(viewport);
  expect(await panel.evaluate(element => element.getBoundingClientRect().right)).toBeLessThanOrEqual(viewport);
  const closingLedger = await (await page.request.get(BACKEND_URL + '/api/ledger?asOf=' + today)).json();
  const closing = closingLedger.accounts.find((account: { id: string }) => account.id === cash.id);
  const reconciled = await page.request.post(BACKEND_URL + '/api/ledger/accounts/' + cash.id + '/reconcile?asOf=' + today, { headers, data: {
    revision: closing.revision, statementEuro: (closing.bookedMinor / 100).toFixed(2), source: 'Synthetic fixture closing statement', commit: true, acceptAdjustment: false,
  } });
  expect(reconciled.ok(), await reconciled.text()).toBeTruthy();
});
