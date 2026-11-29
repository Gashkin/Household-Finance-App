import { expect, test } from '@playwright/test';
import { BACKEND_URL, unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

test.beforeEach(unlockFixture);
test.afterEach(async ({ request }) => { await request.post(BACKEND_URL + '/api/workspace/lock', { headers: { 'X-Workspace-Request': '1' } }); });

test('email reminders explain unavailable configuration without offering an unusable opt in', async ({ page }) => {
  await page.goto('/'); await openWorkspace(page, 'Contracts & subscriptions');
  await page.getByText('Email reminders', { exact: true }).click();
  await expect(page.getByText('Email sending is not configured on this installation.', { exact: false })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Enable email reminders', exact: true })).toHaveCount(0);
});

test('email settings require verification and explicit consent, preserve rejection and allow opt out', async ({ page }, info) => {
  // UI transport fixture only. Backend/provider behavior is covered separately with a synthetic mail adapter.
  const saved = { configured: true, address: '', verified: false, enabled: false, deliveries: [] };
  await page.route('**/api/contracts/reminders**', async route => {
    const request = route.request();
    if (request.method() === 'GET') return route.fulfill({ json: saved });
    const body = request.postDataJSON();
    if (request.url().endsWith('/verification')) saved.address = body.address;
    if (request.url().endsWith('/verify')) {
      if (body.code !== '12345678') return route.fulfill({ status: 400, json: { error: 'Invalid or expired verification code.' } });
      saved.verified = true;
    }
    if (request.url().endsWith('/consent')) saved.enabled = body.enabled;
    return route.fulfill({ status: 204 });
  });
  await page.goto('/'); await openWorkspace(page, 'Contracts & subscriptions');
  await page.getByText('Email reminders', { exact: true }).click();
  await page.getByLabel('Email address', { exact: true }).fill('synthetic@example.test');
  await page.getByRole('button', { name: 'Send verification code', exact: true }).click();
  await page.getByLabel('Verification code', { exact: true }).fill('00000000');
  await page.getByRole('button', { name: 'Verify email', exact: true }).click();
  await expect(page.getByRole('alert')).toContainText('Invalid or expired');
  await expect(page.getByRole('button', { name: 'Enable email reminders', exact: true })).toHaveCount(0);
  await page.getByLabel('Verification code', { exact: true }).fill('12345678');
  await page.getByRole('button', { name: 'Verify email', exact: true }).click();
  await expect(page.getByText('Email reminders are off.', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Enable email reminders', exact: true }).click();
  await expect(page.getByText('Email reminders are on.', { exact: true })).toBeVisible();
  await page.screenshot({ path: info.outputPath('email-reminder-settings.png'), fullPage: true });
  await page.getByRole('button', { name: 'Disable email reminders', exact: true }).click();
  await expect(page.getByText('Email reminders are off.', { exact: true })).toBeVisible();
});

