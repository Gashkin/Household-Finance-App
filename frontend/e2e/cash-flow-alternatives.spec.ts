import { test, expect, devices, type Page, type APIRequestContext, type APIResponse } from '@playwright/test';
import { openWorkspace } from './workspace-navigation';
import { PASSWORD } from './workspace-helper';
import { dateInputOffset } from '../src/domain/dates';

test.use({ extraHTTPHeaders: { 'X-Workspace-Request': '1' } });
const editorPassword = 'synthetic-alternative-browser-editor';

async function checked(response: APIResponse) {
  expect(response.ok(), await response.text()).toBeTruthy();
  return response.json();
}

async function signIn(api: APIRequestContext, username: string, password = editorPassword) {
  const response = await api.post('/api/workspace/unlock', {data:{username,password}});
  expect(response.status(), await response.text()).toBe(204);
}

async function editorSession(owner: APIRequestContext, api: APIRequestContext, username: string) {
  const users = await checked(await owner.get('/api/access/users'));
  if (!users.some((user:{username:string}) => user.username === username)) {
    const invitation = await checked(await owner.post('/api/access/invitations',{data:{username}}));
    await checked(await owner.post('/api/access/accept',{data:{code:invitation.code,password:editorPassword,accepted:true}}));
    const enrolled = await checked(await owner.get('/api/access/users'));
    const user = enrolled.find((item:{username:string}) => item.username === username);
    await checked(await owner.put('/api/access/users/'+user.id,{data:{revision:user.revision,roles:['EDITOR'],state:'ACTIVE'}}));
  }
  await signIn(api, username);
}

test.beforeEach(async ({page,request}, info) => {
  await signIn(request, 'owner', PASSWORD);
  // The transient database is shared by the suite. Two editor fixtures per
  // device profile keep the owner's account quota and saved forecast intact.
  await editorSession(request, page.request, 'alternative-planner-'+info.project.name);
});
test.afterEach(async ({page,request}) => {
  await page.request.post('/api/workspace/lock');
  await request.post('/api/workspace/lock');
});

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
    name:'Synthetic comparison '+('a'.repeat(48))+crypto.randomUUID().slice(0,8),kind:'CASH',openingDate:day,openingEuro:'100.00',source:'Synthetic opening statement',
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
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBeTruthy();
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

test('override a commitment occurrence and repair a forecast after its shared account becomes private',
  async ({page, browser, baseURL, request}, info) => {
  const suffix = crypto.randomUUID().slice(0, 8);
  const username = 'alternative-source-'+info.project.name;
  const planner = 'alternative-planner-'+info.project.name;
  const day = (await (await page.request.get('/api/forecast')).json()).today;
  const due = dateInputOffset(day, 1), later = dateInputOffset(day, 3);
  const device = info.project.name === 'mobile' ? devices['iPhone 13'] : devices['Desktop Chrome'];
  const editorContext = await browser.newContext({...device, baseURL, extraHTTPHeaders:{'X-Workspace-Request':'1'}});
  const editor = await editorContext.newPage();
  const api = editor.request;
  try {
    await editorSession(request,api,username);
    const account = await checked(await api.post('/api/ledger/accounts',{data:{
      name:'Private test source '+suffix,kind:'CASH',openingDate:day,openingEuro:'100',source:'Synthetic statement',
    }}));
    const bill = 'Renewal '+suffix;
    await test.step('Move, replace and cancel the real occurrence only in the alternative',async () => {
      const category = await checked(await api.post('/api/ledger/review/categories',{data:{
        name:'Renewals '+suffix,retired:false,budgetEuro:'0',reason:'Synthetic category',
      }}));
      const commitments = '/api/forecast/commitments';
      const original = await checked(await api.get(commitments));
      const scheduleId = crypto.randomUUID();
      await checked(await api.post(commitments+'/batch',{data:{
        revision:original.state.revision,operationId:crypto.randomUUID(),reason:'Synthetic renewal',
        edits:[{id:scheduleId,revision:0,effectiveFrom:day,cancelled:false,rule:{
          name:bill,accountId:account.id,categoryId:category.id,direction:'EXPENSE',certainty:'EXPECTED',
          amountType:'FIXED',amountEuro:'125',frequency:'ONCE',anchor:due,end:null,payrollId:null,offsetDays:0,counterpartId:null,
        }}],
      }}));
      const upcoming = commitments+'/upcoming?from='+day+'&to='+later;
      const occurrence = (await checked(await api.get(upcoming))).find((row:{scheduleId:string}) => row.scheduleId===scheduleId);
      const panel = await alternatives(editor);
      await panel.getByLabel('Alternative name',{exact:true}).fill('Renewal options');
      const composer = panel.getByRole('group',{name:'Add an assumption',exact:true});
      const comparison = panel.getByRole('table',{name:'Cash-flow comparison',exact:true});
      for (const action of ['MOVE','REPLACE','CANCEL']) {
        if (action !== 'MOVE') await panel.getByRole('button',{name:'Remove assumption 1',exact:true}).click();
        await composer.getByLabel('Change',{exact:true}).selectOption(action);
        await composer.getByRole('combobox',{name:'Expectation',exact:true}).selectOption(occurrence.id);
        if (action === 'MOVE') await composer.getByLabel('New date').fill(later);
        if (action === 'REPLACE') await composer.getByLabel('Amount in euros').fill('40');
        await composer.getByRole('button',{name:'Add to alternative'}).click();
        await panel.getByRole('button',{name:'Save and compare'}).click();
        if (action === 'MOVE') {
          const shortfall = comparison.getByRole('row',{name:/First shortfall/});
          await expect(shortfall.getByRole('cell').first()).toHaveText(due);
          await expect(shortfall.getByRole('cell').last()).toHaveText(later);
        } else {
          const closing = comparison.getByRole('row',{name:/Closing position/});
          await expect(closing.getByRole('cell').first()).toHaveText('-€25.00');
          await expect(closing.getByRole('cell').last()).toHaveText(action === 'REPLACE' ? '€60.00' : '€100.00');
        }
      }
      const actual = (await checked(await api.get(upcoming))).find((row:{id:string}) => row.id===occurrence.id);
      expect(actual).toEqual(occurrence);
      expect(await checked(await api.get('/api/ledger/accounts/'+account.id+'/activity'))).toEqual([]);
    });

    await test.step('Withdraw access and repair or delete without exposing the source',async () => {
      const accountPath = '/api/ledger/accounts/'+account.id;
      const shared = await checked(await api.put(accountPath+'/sharing',{data:{revision:account.revision,shared:true}}));
      await checked(await api.post(accountPath+'/reconcile?asOf='+day,{data:{
        revision:shared.revision,statementEuro:'100',source:'Synthetic shared statement',commit:true,acceptAdjustment:false,
      }}));
      await signIn(page.request,planner);
      const prior = await checked(await page.request.get('/api/forecast'));
      const id = crypto.randomUUID(), sensitiveLabel = 'Restricted renewal '+suffix;
      await checked(await page.request.post('/api/forecast',{data:{
        revision:prior.plan?.revision ?? prior.hiddenPlanRevision ?? 0,name:'Shared baseline',acknowledged:true,
        baseline:{mode:'SHARED_LEDGER',date:day},endDate:later,reserveEuro:'0',
        events:[{id,date:due,label:sensitiveLabel,direction:'EXPENSE',certainty:'EXPECTED',amountEuro:'12.34',source:'Synthetic bill'}],
      }}));
      const panel = await alternatives(page);
      await panel.getByLabel('Alternative name',{exact:true}).fill('Shared-source alternative');
      await panel.getByLabel('Comparison basis').selectOption('FORECAST');
      const composer = panel.getByRole('group',{name:'Add an assumption',exact:true});
      await composer.getByLabel('Change',{exact:true}).selectOption('REPLACE');
      await composer.getByRole('combobox',{name:'Expectation',exact:true}).selectOption(id);
      await composer.getByLabel('Amount in euros').fill('7.65');
      await composer.getByRole('button',{name:'Add to alternative'}).click();
      await panel.getByRole('button',{name:'Save and compare'}).click();
      await expect(panel.getByRole('table',{name:'Cash-flow comparison',exact:true})).toBeVisible();
      const alternativeId = await panel.getByLabel('Open an alternative').inputValue();
      await expect(panel.getByRole('list',{name:'Scenario assumptions'})).toContainText(sensitiveLabel);

      const accounts = (await checked(await api.get('/api/ledger?asOf='+day))).accounts;
      const current = accounts.find((row:{id:string}) => row.id===account.id);
      await checked(await api.put(accountPath+'/sharing',{data:{revision:current.revision,shared:false}}));
      await signIn(page.request,planner);
      expect((await page.request.get(accountPath+'/activity')).ok()).toBeFalsy();
      const reopened = await alternatives(page);
      await reopened.getByLabel('Open an alternative').selectOption(alternativeId);
      await expect(reopened.getByRole('status')).toContainText('Remove every unavailable assumption');
      await expect(reopened.getByRole('table',{name:'Cash-flow comparison',exact:true})).toHaveCount(0);
      await expect(reopened).not.toContainText(sensitiveLabel);
      await expect(reopened).not.toContainText('€7.65');
      await reopened.getByRole('button',{name:'Remove assumption 1',exact:true}).click();
      await reopened.getByRole('button',{name:'Save and compare'}).click();
      await expect(reopened.getByRole('status')).toHaveText('Alternative saved.');
      await reopened.getByRole('button',{name:'Reload saved alternatives'}).click();
      await expect(reopened.getByLabel('Alternative name',{exact:true})).toHaveValue('Shared-source alternative');
      await expect(reopened.getByRole('list',{name:'Scenario assumptions'})).toHaveCount(0);
      await reopened.getByRole('button',{name:'Delete alternative',exact:true}).click();
      await reopened.getByRole('button',{name:'Confirm deletion',exact:true}).click();
      await expect(reopened.getByRole('status')).toHaveText('Alternative deleted.');
      const list = await checked(await page.request.get('/api/forecast/alternatives'));
      expect(list.some((item:{id:string})=>item.id===alternativeId)).toBe(false);
    });
  } finally {
    await api.post('/api/workspace/lock');
    await editorContext.close();
  }
});
