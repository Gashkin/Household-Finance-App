import { test, expect, type Page } from '@playwright/test';
import { openWorkspace } from './workspace-navigation';
import { unlockFixture } from './workspace-helper';
import { dateInputOffset } from '../src/domain/dates';

test.use({ extraHTTPHeaders: { 'X-Workspace-Request': '1' } });
test.beforeEach(unlockFixture);
test.afterEach(async ({ page }) => { await page.request.post('/api/workspace/lock'); });

async function alternatives(page: Page) {
  await page.goto('/');
  await openWorkspace(page, 'Plan ahead');
  await page.getByRole('button', { name: 'Cash-flow alternatives', exact: true }).click();
  return page.getByRole('region', { name: 'Cash-flow alternatives' });
}

test('reopen named forecast changes, recalculate with new evidence and repair a missing expectation', async ({page}) => {
  const prior = await (await page.request.get('/api/forecast')).json();
  const day = prior.today, next = dateInputOffset(day, 1), end = dateInputOffset(day, 7);
  const event = (label: string, amountEuro: string) => ({
    id: crypto.randomUUID(), date: next, label, direction: 'EXPENSE', certainty: 'EXPECTED',
    amountEuro, source: 'Synthetic expectation',
  });
  const events = [event('Replace this bill', '20'), event('Delay this bill', '15'), event('Cancel this bill', '5')];
  const base = { name: 'Synthetic scenario source', acknowledged: true, endDate: end, reserveEuro: '0',
    baseline: { mode: 'MANUAL', date: day, cashEuro: '100', pendingEuro: '0', source: 'Synthetic estimate' }, events };
  const initial = await page.request.post('/api/forecast', { data: { ...base, revision: prior.plan?.revision || prior.hiddenPlanRevision || 0 } });
  expect(initial.ok(), await initial.text()).toBeTruthy();
  const revision = (await initial.json()).plan.revision;
  const panel = await alternatives(page);
  await panel.getByLabel('Alternative name', {exact:true}).fill('Later bills');
  await panel.getByLabel('Comparison basis').selectOption('FORECAST');
  const composer = panel.getByRole('group', {name:'Add an assumption', exact:true});
  await composer.getByLabel('Expectation name').fill('Extra income');
  await composer.getByLabel('Direction').selectOption('INCOME');
  await composer.getByLabel('Amount in euros').fill('30');
  await composer.getByLabel('New date').fill(next);
  await composer.getByRole('button',{name:'Add to alternative'}).click();
  await composer.getByLabel('Change',{exact:true}).selectOption('REPLACE');
  await composer.getByLabel('Expectation',{exact:true}).selectOption(events[0].id);
  await composer.getByLabel('Amount in euros').fill('25');
  await composer.getByRole('button',{name:'Add to alternative'}).click();
  await composer.getByLabel('Change',{exact:true}).selectOption('MOVE');
  await composer.getByLabel('Expectation',{exact:true}).selectOption(events[1].id);
  await composer.getByLabel('New date').fill(end);
  await composer.getByRole('button',{name:'Add to alternative'}).click();
  await composer.getByLabel('Change',{exact:true}).selectOption('CANCEL');
  await composer.getByLabel('Expectation',{exact:true}).selectOption(events[2].id);
  await composer.getByRole('button',{name:'Add to alternative'}).click();
  await panel.getByRole('button',{name:'Save and compare'}).click();
  const closing = panel.getByRole('row',{name:/Closing position/});
  await expect(closing).toContainText('€60.00');
  await expect(closing).toContainText('€90.00');
  const id = await panel.getByLabel('Open an alternative').inputValue();
  const updated = await page.request.post('/api/forecast', {data:{...base, revision, baseline:{...base.baseline,cashEuro:'120'}}});
  expect(updated.ok(),await updated.text()).toBeTruthy();
  const reopened = await alternatives(page);
  await reopened.getByLabel('Open an alternative').selectOption(id);
  await expect(closing).toContainText('€110.00');
  const missing = await page.request.post('/api/forecast',{data:{...base, revision:(await updated.json()).plan.revision,events:events.slice(1)}});
  expect(missing.ok(),await missing.text()).toBeTruthy();
  await reopened.getByRole('button',{name:'Reload saved alternatives'}).click();
  await expect(reopened.getByRole('status')).toContainText('Remove every unavailable assumption');
  await expect(reopened.getByRole('button',{name:'Save and compare'})).toBeDisabled();
  await expect(closing).toHaveCount(0);
  await reopened.getByRole('button',{name:'Remove assumption 2',exact:true}).click();
  await reopened.getByRole('button',{name:'Save and compare'}).click();
  await expect(closing).toContainText('€115.00');
  await reopened.getByRole('button',{name:'Delete alternative',exact:true}).click();
  await reopened.getByRole('button',{name:'Confirm deletion',exact:true}).click();
  await expect(reopened.getByRole('status')).toContainText('Alternative deleted');
  const finalPlan = await (await page.request.get('/api/forecast')).json();
  expect(finalPlan.plan.revision).toBe((await missing.json()).plan.revision);
});

test('fixed and relative account positions follow their distinct saved assumptions', async ({page}) => {
  const day = (await (await page.request.get('/api/forecast')).json()).today;
  const created = await page.request.post('/api/ledger/accounts', {data:{
    name:'Synthetic comparison '+crypto.randomUUID().slice(0,8),kind:'CASH',openingDate:day,openingEuro:'100.00',source:'Synthetic opening statement',
  }});
  expect(created.ok(),await created.text()).toBeTruthy();
  const account = await created.json();
  const panel = await alternatives(page);
  const composer = panel.getByRole('group',{name:'Add an assumption',exact:true});
  async function create(action: string, name: string, amount: string) {
    await panel.getByLabel('Alternative name',{exact:true}).fill(name);
    await composer.getByLabel('Change',{exact:true}).selectOption(action);
    await composer.getByLabel('Account',{exact:true}).selectOption(account.id);
    await composer.getByLabel('Amount in euros').fill(amount);
    await composer.getByRole('button',{name:'Add to alternative'}).click();
    await panel.getByRole('button',{name:'Save and compare'}).click();
    await expect(panel.getByRole('status')).toHaveText('Alternative saved.');
    return panel.getByLabel('Open an alternative').inputValue();
  }
  const fixed = await create('FIXED','Fixed opening','110');
  const household = panel.getByRole('table',{name:'Cash-flow comparison',exact:true});
  const firstClosing = await household.getByRole('row',{name:/Closing position/}).getByRole('cell').last().innerText();
  await panel.getByRole('button',{name:'New alternative',exact:true}).click();
  const relative = await create('RELATIVE','Relative opening','10');
  const closing = household.getByRole('row',{name:/Closing position/}).getByRole('cell').last();
  await expect(closing).toHaveText(firstClosing);
  const activity = await page.request.post('/api/ledger/accounts/'+account.id+'/activity',{data:{
    revision:account.revision,row:{reference:'synthetic-'+crypto.randomUUID(),date:day,description:'Synthetic income',amountEuro:'20.00',status:'BOOKED',kind:'ACTIVITY'},
    source:'Synthetic statement',acknowledgedOverlap:true,
  }});
  expect(activity.ok(),await activity.text()).toBeTruthy();
  await panel.getByLabel('Open an alternative').selectOption(fixed);
  await expect(closing).toHaveText(firstClosing);
  await panel.getByLabel('Open an alternative').selectOption(relative);
  await expect(closing).not.toHaveText(firstClosing);
  await expect(panel.getByText('Source evidence changed since this alternative was saved.',{exact:false})).toBeVisible();
  await panel.locator('summary').filter({hasText:account.name}).click();
  const detail = panel.getByRole('table',{name:account.name+' comparison',exact:true});
  await expect(detail.getByRole('row',{name:/Closing position/})).toContainText('€120.00');
  await expect(detail.getByRole('row',{name:/Closing position/})).toContainText('€130.00');
});
