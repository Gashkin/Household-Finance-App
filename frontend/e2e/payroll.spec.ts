import { expect, test } from '@playwright/test';
import { unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

// A generated single-page text PDF, with byte offsets computed from ASCII input.
function syntheticPayslip() {
  const pageText = ['Ordinary earnings 3000.00', 'Employee pension 100.00', 'Employer pension 200.00',
    'Other deductions 600.00', 'Net pay 2300.00', 'Bonus 0.00', 'Reimbursement 0.00', 'BIK 0.00'];
  const stream = 'BT /F1 14 Tf 50 750 Td 20 TL ' + pageText.map(t => '(' + t + ') Tj T*').join(' ') + ' ET';
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    '<< /Length ' + stream.length + ' >>\nstream\n' + stream + '\nendstream',
  ];
  let pdf = '%PDF-1.4\n';
  const offsets = [0];
  for (const [i, body] of objects.entries()) {
    offsets.push(pdf.length);
    pdf += (i + 1) + ' 0 obj\n' + body + '\nendobj\n';
  }
  const xref = pdf.length;
  pdf += 'xref\n0 6\n0000000000 65535 f \n';
  for (const offset of offsets.slice(1)) pdf += String(offset).padStart(10, '0') + ' 00000 n \n';
  return Buffer.from(pdf + 'trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n');
}

test.beforeEach(unlockFixture);
test.afterEach(async ({ page }) => {
  await page.request.post('/api/workspace/lock', { headers: { 'X-Workspace-Request': '1' } });
});

test('review a synthetic PDF and reopen its frozen pension comparison', async ({ page }, info) => {
  test.setTimeout(75_000);
  const reference = 'Slip-' + info.project.name + '-' + Date.now();
  await page.goto('/');
  await openWorkspace(page, 'Pay & pension');
  await page.getByRole('button', { name: 'Add payslip' }).click();
  await page.getByLabel('Job or pay source').fill('Synthetic employment');
  await page.getByLabel('Payslip reference').fill(reference);
  await page.getByLabel('Pay date', { exact: true }).fill('2026-03-20');
  await page.getByRole('combobox', { name: 'Pay frequency', exact: true }).selectOption('MONTHLY');
  await page.getByRole('combobox', { name: 'Pay run', exact: true }).selectOption('REGULAR');
  await page.getByLabel('Layout name').fill('Synthetic browser layout');
  await page.getByRole('button', { name: 'Edit remembered labels' }).click();
  await page.getByLabel('Regular cash gross source label').fill('Ordinary earnings');
  await page.getByRole('button', { name: 'Save remembered labels' }).click();
  await page.getByLabel('Payslip document').setInputFiles({
    name: 'synthetic-period.pdf', mimeType: 'application/pdf', buffer: syntheticPayslip(),
  });
  await page.getByRole('button', { name: 'Extract fields' }).click();
  await expect(page.getByLabel('Regular cash gross (€)', { exact: true })).toHaveValue('3000.00');
  await expect(page.getByLabel('Net pay (€)', { exact: true })).toHaveValue('2300.00');
  await page.getByRole('button', { name: 'Save reviewed payslip' }).click();
  await page.getByRole('button', { name: 'Compare pension contribution' }).click();
  await page.getByLabel('Assumptions date').fill('2026-03-31');
  await page.getByRole('combobox', { name: 'Assumption status', exact: true }).selectOption('ESTIMATED');
  await page.getByLabel('Age in tax year').fill('42');
  await page.getByLabel('Relevant annual earnings (€)').fill('40000');
  await page.getByLabel('Prior eligible contributions (€)').fill('1000');
  await page.getByLabel('Extra employee contribution (€)').fill('250');
  await page.getByRole('combobox', { name: 'Assumed income-tax rate (%)', exact: true }).selectOption('40');
  await page.getByLabel('Assumption source').fill('Synthetic March estimate');
  await page.getByRole('button', { name: 'Calculate comparison' }).click();
  await expect(page.getByRole('region', { name: 'Comparison result' }).getByText('€100.00', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Save to Financial plans' }).click();
  await expect(page.getByRole('heading', { name: 'Financial plans', exact: true })).toBeVisible();
  const saved = page.getByLabel('Financial plan title');
  await expect(saved).toHaveValue('Pension contribution comparison · 2026-03-31');
  const id = await page.getByRole('combobox', { name: 'Saved plans', exact: true }).inputValue();
  await openWorkspace(page, 'Pay & pension');
  await openWorkspace(page, 'Financial plans');
  await page.getByRole('combobox', { name: 'Saved plans', exact: true }).selectOption(id);
  await expect(saved).toHaveValue('Pension contribution comparison · 2026-03-31');
  await expect(page.getByLabel('Evidence 1 summary', { exact: true })).toHaveValue(new RegExp(reference));
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
});
