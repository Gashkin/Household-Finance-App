import { expect, test } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import { unlockFixture } from './workspace-helper';
import { openWorkspace } from './workspace-navigation';

test.beforeEach(unlockFixture);
test.afterEach(async ({ page }) => {
  await page.request.post('/api/workspace/lock', { headers: { 'X-Workspace-Request': '1' } });
});
test('value, correct, share and withdraw a holding from historical exports', async ({page},info) => {
  const name = 'Fixture property ' + info.project.name + Date.now();
  await page.goto('/');
  await openWorkspace(page,'Net worth');
  await page.getByLabel('Starting date').fill('2025-01-01');
  await page.getByLabel('Ending date').fill('2025-12-31');
  await page.getByLabel('Holding name').fill(name);
  await page.getByLabel('Valuation date').fill('2025-02-01');
  await page.getByLabel('Value (€)', {exact:true}).fill('1200.01');
  await page.getByLabel('Valuation source').fill('private first observation');
  await page.getByRole('button',{name:'Create private holding'}).click();
  const row=page.getByRole('row').filter({has:page.getByRole('rowheader',{name:new RegExp(name)})});
  await expect(row).toContainText('First recorded');
  await expect(row).toContainText('€1,200.01');
  await page.getByLabel('Valuation date').fill('2025-02-01');
  await page.getByLabel('Value (€)', {exact:true}).fill('1205.02');
  await page.getByLabel('Valuation source').fill('private corrected source');
  await page.getByRole('button',{name:'Save dated value'}).click();
  await expect(row).toContainText('€1,205.02');
  await page.getByText('Valuation history',{exact:true}).click();
  await expect(page.getByRole('listitem').filter({hasText:'private first observation'})).toBeVisible();
  await page.getByRole('button',{name:'Share holding with household'}).click();
  await expect(page.getByRole('button',{name:'Make private'})).toBeVisible();
  await page.getByLabel('Balance sheet scope').selectOption('SHARED');
  await expect(row).toContainText('Shared valuation');
  await expect(page.getByText('private corrected source',{exact:true})).toHaveCount(0);
  const downloaded=page.waitForEvent('download');
  await page.getByRole('link',{name:'Download comparison (JSON)'}).click();
  const file=await (await downloaded).path();
  const report=JSON.parse(await readFile(file!, 'utf8'));
  expect(report.rows.find((r:{name:string})=>r.name===name).end.signedMinor).toEqual(120502);
  expect(JSON.stringify(report)).not.toContain('private corrected source');
  await page.getByLabel('Balance sheet scope').selectOption('VISIBLE');
  await page.getByRole('combobox',{name:'Holding',exact:true}).selectOption({label:name});
  await page.getByRole('button',{name:'Make private'}).click();
  await expect(page.getByRole('button',{name:'Share holding with household'})).toBeVisible();
  await page.getByLabel('Balance sheet scope').selectOption('SHARED');
  await expect(page.getByRole('heading',{name:'Recorded net worth'})).toBeVisible();
  await expect(row).toHaveCount(0);
  expect(await page.evaluate(()=>document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
});

test('recover a committed create after a lost response and add a distinct holding', async ({page},info) => {
  const name = 'Recovery fixture ' + info.project.name + Date.now();
  await page.goto('/');
  await openWorkspace(page,'Net worth');
  await page.getByLabel('Holding name').fill(name + ' A');
  await page.getByLabel('Value (€)', {exact:true}).fill('10.01');
  await page.getByLabel('Valuation source').fill('Synthetic first value');
  await page.route('**/api/net-worth/holdings/*',async route => {
    const saved = await route.fetch();
    expect(saved.status()).toBe(204);
    await route.abort('failed');
  },{times:1});
  await page.getByRole('button',{name:'Create private holding'}).click();
  await page.getByRole('button',{name:'Refresh saved records'}).click();
  await expect(page.getByText('Recovered the saved holding.',{exact:false})).toBeVisible();
  const picker = page.getByRole('combobox',{name:'Holding',exact:true});
  await expect(picker.locator('option:checked')).toHaveText(name + ' A');
  await picker.selectOption('');
  await page.getByLabel('Holding name').fill(name + ' B');
  await page.getByLabel('Value (€)',{exact:true}).fill('20.02');
  await page.getByLabel('Valuation source').fill('Synthetic second value');
  await page.getByRole('button',{name:'Create private holding'}).click();
  await expect(picker.locator('option:checked')).toHaveText(name + ' B');
  const editor = await (await page.request.get('/api/net-worth/editor')).json();
  const owned = editor.holdings.filter((h:{name:string}) => h.name.startsWith(name));
  expect(owned).toHaveLength(2);
  for (const h of owned) {
    const history=await (await page.request.get('/api/net-worth/holdings/'+h.id+'/history')).json();
    expect(history).toHaveLength(1);
    expect(history[0].amountMinor).toEqual(h.name.endsWith(' A') ? 1001 : 2002);
  }
  const query = new URLSearchParams({from:await page.getByLabel('Starting date').inputValue(),
    to:await page.getByLabel('Ending date').inputValue(),scope:'VISIBLE'});
  const report=await (await page.request.get('/api/net-worth/export?'+query)).json();
  const amounts=report.rows.filter((r:{name:string})=>r.name.startsWith(name)).map((r:{end:{signedMinor:number}})=>r.end.signedMinor);
  expect(amounts.sort((a:number,b:number)=>a-b)).toEqual([1001,2002]);
});
