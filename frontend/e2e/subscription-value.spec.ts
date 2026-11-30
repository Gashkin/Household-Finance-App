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
  const path = '/workspaces/planning/contracts?contract=' + detail.summary.id;
  await page.goto(path);
  const panel = page.getByRole('region', { name: 'Subscription cost and value' });
  await expect(panel.getByText('144.00 EUR', { exact: true })).toBeVisible();
  await panel.getByLabel('Assumed change date').fill(today);
  await panel.getByLabel('Alternative price', { exact: true }).fill('6.00');
  await panel.getByLabel('Assumed exit or change fee', { exact: true }).fill('0.00');
  await panel.getByLabel('Scenario assumptions and sources').fill('Synthetic advertised plan; effective date and zero fee assumed.');
  await panel.getByLabel('Reported uses in this exact spend period').fill('4');
  await panel.getByLabel('Usage count source or note').fill('Synthetic dated usage diary');
  await panel.getByRole('button', { name: 'Recalculate cost and value' }).click();
  await expect(panel.getByText('No charge evidence selected. Actual spend is unavailable.')).toBeVisible();
  await expect(panel.getByRole('row').filter({ has: page.getByRole('rowheader', { name: 'DOWNGRADE', exact: true }) })).toContainText('EUR');
  const unchanged = await (await page.request.get(BACKEND_URL + '/api/contracts/' + detail.summary.id)).json();
  expect(unchanged).toEqual(detail);
  await panel.getByRole('button', { name: 'Save analysis inputs' }).click();
  await expect(panel.getByLabel('Usage count source or note')).toHaveValue('Synthetic dated usage diary');
  await page.reload();
  await expect(panel.getByLabel('Reported uses in this exact spend period')).toHaveValue('4');
  await panel.getByLabel('Reviewed comparison').selectOption('DOWNGRADE');
  await panel.getByLabel('Lifecycle decision').selectOption('RENEW');
  await panel.getByRole('button', { name: 'Record reviewed comparison decision' }).click();
  await expect(page.getByText(/Decision: Renew/)).toBeVisible();
  await expect(page.getByRole('button', { name: 'Continue with provider', exact: true })).toBeVisible();
  const current = await (await page.request.get(BACKEND_URL + '/api/contracts/' + detail.summary.id)).json();
  expect(current.terms[0].term.attempts).toEqual([]); expect(current.terms[0].term.confirmation).toBeNull();
  await page.screenshot({ path: info.outputPath('subscription-value.png'), fullPage: true });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
});
