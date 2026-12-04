import { expect, test } from '@playwright/test';
import { BACKEND_URL, unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

const headers = { 'X-Workspace-Request': '1' };
test.beforeEach(unlockFixture);
test.afterEach(async ({ request }) => {
  await request.post(BACKEND_URL + '/api/workspace/lock', { headers });
});

test('review a rolling subscription, follow the alert, and record provider closure', async ({ page }, info) => {
  const name = 'Synthetic streaming ' + info.project.name + ' ' + Date.now();
  const inboxResponse = await page.request.get(BACKEND_URL + '/api/contracts/alerts');
  expect(inboxResponse.ok()).toBeTruthy();
  const { today } = await inboxResponse.json();
  const tomorrow = new Date(Date.parse(today) + 86_400_000).toISOString().slice(0, 10);
  await page.goto('/');
  await openWorkspace(page, 'Contracts & subscriptions');
  await page.getByRole('button', { name: 'Add contract or subscription' }).click();
  await page.getByLabel('Contract name').fill(name);
  await page.getByLabel('Record type').selectOption('SUBSCRIPTION');
  await page.getByLabel('Provider', { exact: true }).fill('Synthetic Video');
  await page.getByLabel('Billing frequency').selectOption('MONTHLY');
  await page.getByLabel('Review target').fill(today);
  await page.getByLabel('Level of usage').selectOption('UNUSED');
  await page.getByLabel('Cancellation assessment').selectOption('CONSIDER_CANCELLING');
  await page.getByText('Dates and evidence', { exact: true }).click();
  const notice = page.getByRole('group', { name: 'Notice deadline', exact: true });
  await notice.getByLabel('Certainty').selectOption('ESTIMATED');
  await notice.getByLabel('Date', { exact: true }).fill(tomorrow);
  await notice.getByLabel('Source', { exact: true }).fill('Synthetic estimate');
  await page.getByRole('button', { name: 'Save contract', exact: true }).click();
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();
  await expect(page.getByText('No verified cutoff', { exact: true })).toBeVisible();
  await expect(page.getByText('Estimated · ' + tomorrow)).toBeVisible();

  await page.getByRole('button', { name: /Review inbox/ }).click();
  const alert = page.getByRole('listitem').filter({ has: page.getByRole('link', { name, exact: true }) });
  await expect(alert).toContainText('Due · Unread');
  await alert.getByRole('button', { name: 'Mark read' }).click();
  await expect(alert.getByRole('button', { name: 'Mark read' })).toHaveCount(0);
  await alert.getByLabel('Snooze until').fill(tomorrow);
  await alert.getByRole('button', { name: 'Snooze', exact: true }).click();
  await expect(alert).toContainText('Snoozed until ' + tomorrow);
  await page.reload();
  await expect(alert).toContainText('Snoozed until ' + tomorrow);
  await alert.getByRole('link', { name, exact: true }).click();
  await expect(page).toHaveURL(/contract=.*&term=/);
  await expect(page.getByRole('heading', { name, exact: true })).toBeVisible();

  await page.getByRole('button', { name: 'Review decision', exact: true }).click();
  await page.getByRole('combobox', { name: 'Decision', exact: true }).selectOption('CANCEL');
  await page.getByLabel('Decision notes or evidence').fill('Synthetic assessment');
  await page.getByRole('button', { name: 'Record decision', exact: true }).click();
  await expect(page.getByText('Subscription · Active · Private')).toBeVisible();
  await expect(page.getByText(/Decision: Cancel/)).toBeVisible();

  await page.getByRole('button', { name: 'Continue with provider', exact: true }).click();
  const guide = page.getByRole('region', { name: 'Provider action guide' });
  await expect(guide.getByRole('button', { name: 'Prepare provider guidance' })).toBeDisabled();
  await guide.getByLabel('Who bills this subscription?').selectOption('OTHER');
  await guide.getByRole('checkbox').check();
  await guide.getByRole('button', { name: 'Prepare provider guidance' }).click();
  await expect(guide.getByText(/no verified link/)).toBeVisible();
  await expect(guide.getByRole('link')).toHaveCount(0);
  await guide.getByLabel('Who bills this subscription?').selectOption('PAYPAL');
  await expect(guide.getByRole('checkbox')).not.toBeChecked();
  await expect(guide.getByText(/no verified link/)).toHaveCount(0);
  await guide.getByRole('checkbox').check();
  await guide.getByRole('button', { name: 'Prepare provider guidance' }).click();
  await expect(guide.getByText(/does not establish termination/)).toBeVisible();
  await guide.getByLabel('Who bills this subscription?').selectOption('NETFLIX');
  await guide.getByRole('checkbox').check();
  await guide.getByRole('button', { name: 'Prepare provider guidance' }).click();
  const official = guide.getByRole('link', { name: 'Open official provider guidance (new tab)' });
  await expect(official).toHaveAttribute('href', 'https://help.netflix.com/en/node/407');
  await expect(official).toHaveAttribute('rel', 'noopener noreferrer');
  await expect(official).toHaveAttribute('referrerpolicy', 'no-referrer');
  await expect(guide.getByText('No action has been sent or confirmed by this app.')).toBeVisible();
  const contractId = new URL(page.url()).searchParams.get('contract');
  const unchanged = await (await page.request.get(BACKEND_URL + '/api/contracts/' + contractId)).json();
  expect(unchanged.revision).toBe(2);
  expect(unchanged.terms[0].term.attempts).toEqual([]);
  expect(unchanged.terms[0].term.confirmation).toBeNull();
  await page.screenshot({ path: info.outputPath('provider-guide.png'), fullPage: true });
  await page.reload();
  await expect(page.getByRole('region', { name: 'Provider action guide' })).toHaveCount(0);
  await page.getByRole('button', { name: 'Continue with provider', exact: true }).click();
  await guide.getByLabel('Who bills this subscription?').selectOption('NETFLIX');
  await guide.getByRole('checkbox').check();
  await guide.getByRole('button', { name: 'Prepare provider guidance' }).click();
  await guide.getByRole('button', { name: 'Log what I attempted' }).click();
  await page.getByLabel('Action record').fill('Synthetic request sent');
  await page.getByRole('button', { name: 'Record attempted action', exact: true }).click();
  await expect(page.getByText(/Attempted: Cancel/)).toBeVisible();
  await page.getByRole('button', { name: 'Record provider confirmation', exact: true }).click();
  await page.getByRole('combobox', { name: 'Provider outcome', exact: true }).selectOption('CANCELLED');
  await page.getByLabel('Provider evidence').fill('Synthetic confirmation reference');
  await page.getByRole('button', { name: 'Save provider confirmation', exact: true }).click();
  await expect(page.getByText('Subscription · Closed · Private')).toBeVisible();
  await expect(page.getByText(/Provider confirmed cancelled/)).toBeVisible();
  await expect(page.getByText(/Owner-recorded evidence; not independently verified/)).toBeVisible();
  await expect(page.getByRole('button', { name: 'Continue with provider', exact: true })).toHaveCount(0);
  await page.getByRole('button', { name: /Review inbox/ }).click();
  await expect(alert).toContainText('Completed');
  await expect(alert.getByRole('button')).toHaveCount(0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
});

test('candidate prefill is cleared after navigation and saving before manual creation', async ({ page }, info) => {
  const merchant = 'Synthetic discovery ' + info.project.name + ' ' + Date.now();
  await page.route('**/api/contracts/discover', route => route.fulfill({ json: [{
    id: 'synthetic-candidate', accountId: 'synthetic-account', accountName: 'Synthetic cash',
    merchant, currency: 'EUR', frequency: 'MONTHLY', typicalAmountMinor: 1299, amountSpreadPercent: 0,
    charges: [{ date: '2026-09-01', amountMinor: 1299, transactionId: 'synthetic-transaction' }],
    explanation: 'Synthetic candidate for form lifecycle regression',
  }] }));
  await page.goto('/');
  await openWorkspace(page, 'Contracts & subscriptions');
  const review = page.getByRole('button', { name: 'Review as subscription' });
  const register = page.getByRole('button', { name: 'Contract register', exact: true });
  const add = page.getByRole('button', { name: 'Add contract or subscription', exact: true });
  const assertManual = async () => {
    await add.click();
    await expect(page.getByLabel('Contract name', { exact: true })).toHaveValue('');
    await expect(page.getByLabel('Record type')).toHaveValue('CONTRACT');
    await expect(page.getByLabel('Provider', { exact: true })).toHaveValue('');
    await page.getByText('Linked bill or transaction', { exact: true }).click();
    await expect(page.getByRole('combobox', { name: 'Transaction account', exact: true })).toHaveValue('');
  };
  await review.click();
  await expect(page.getByLabel('Contract name', { exact: true })).toHaveValue(merchant);
  await register.click();
  await assertManual();
  await page.getByRole('button', { name: 'Back', exact: true }).click();
  await review.click();
  await page.getByText('Linked bill or transaction', { exact: true }).click();
  await expect(page.getByRole('combobox', { name: 'Transaction account', exact: true })).toHaveValue('synthetic-account');
  // This fixture tests form lifetime; remove the synthetic, nonpersisted reference before real saving.
  await page.getByRole('combobox', { name: 'Transaction account', exact: true }).selectOption('');
  await page.getByRole('button', { name: 'Save contract', exact: true }).click();
  await expect(page.getByRole('heading', { name: merchant, exact: true })).toBeVisible();
  await register.click();
  await assertManual();
});
