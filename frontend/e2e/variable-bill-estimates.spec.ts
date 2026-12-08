import {test,expect} from '@playwright/test';
import {unlockFixture} from './workspace-helper';
import {openWorkspace} from './workspace-navigation';
test.use({extraHTTPHeaders:{'X-Workspace-Request':'1'}});
test.beforeEach(unlockFixture);
test.afterEach(async({request})=>{await request.post('/api/workspace/lock');});

test('review complete bill history, recover an accepted amount and compare the actual',async({page},info)=>{
 test.setTimeout(120000);
 const today=new Date().toLocaleDateString('en-CA',{timeZone:'Europe/Dublin'});
 const month=(offset:number)=>{const d=new Date(today+'T12:00:00Z');d.setUTCMonth(d.getUTCMonth()+offset);return d.toISOString().slice(0,10);};
 const suffix=crypto.randomUUID().slice(0,8),name='Synthetic variable electricity '+suffix;
 const post=async(path:string,data:unknown)=>{const r=await page.request.post(path,{data});expect(r.ok(),await r.text()).toBeTruthy();return r.json();};
 const account=await post('/api/ledger/accounts',{name:'Synthetic cash '+suffix,kind:'CASH',openingDate:'2000-01-01',openingEuro:'1000.00',source:'Synthetic statement'});
 const category=await post('/api/ledger/review/categories',{revision:0,name:'Synthetic utility '+suffix,monthlyBudgetEuro:'0.00',reason:'Synthetic category'});
 const base=await(await page.request.get('/api/forecast/commitments')).json();const schedule=crypto.randomUUID(),target=schedule+'/'+today;
 const bill=await post('/api/forecast/commitments/batch',{revision:base.state.revision,operationId:crypto.randomUUID(),reason:'Synthetic history',edits:[{id:schedule,revision:0,effectiveFrom:month(-3),cancelled:false,rule:{name,accountId:account.id,categoryId:category.id,direction:'EXPENSE',certainty:'EXPECTED',amountType:'ESTIMATED',amountEuro:'25.00',frequency:'MONTHLY',anchor:month(-3),end:null,payrollId:null,offsetDays:0,counterpartId:null}}]});
 let revision=bill.revision,accountRevision=0;
 for(let i=3;i>=1;i--){
  const date=month(-i),reference='synthetic-'+suffix+'-'+i;
  await post('/api/ledger/accounts/'+account.id+'/activity',{revision:accountRevision,row:{reference,date,description:'Synthetic full bill',amountEuro:'-'+(8+i)+'.00',status:'BOOKED',kind:'ACTIVITY'},source:'Synthetic receipt',acknowledgedOverlap:true});accountRevision++;
  const rows=await(await page.request.get('/api/ledger/accounts/'+account.id+'/activity')).json();const entry=rows.find((e:{reference:string})=>e.reference===reference);
  const classified=await page.request.put('/api/ledger/review/activity/'+entry.id,{data:{revision:accountRevision,categoryId:category.id,state:'CONFIRMED',reason:'Synthetic reviewed bill',offerRule:false}});expect(classified.ok()).toBeTruthy();accountRevision++;
  const next=await post('/api/forecast/commitments/occurrence',{revision,operationId:crypto.randomUUID(),reason:'Synthetic explicit full match',occurrenceId:schedule+'/'+date,date:null,amountEuro:null,skip:false,entryId:entry.id,action:'MATCH',accountRevision});revision=next.revision;
 }
 const moved=new Date(today+'T12:00:00Z');moved.setUTCDate(moved.getUTCDate()+2);const due=moved.toISOString().slice(0,10);
 await post('/api/forecast/commitments/occurrence',{revision,operationId:crypto.randomUUID(),reason:'Synthetic moved date',occurrenceId:target,date:due,amountEuro:'25.00',skip:false,entryId:null,action:'OVERRIDE',accountRevision:null});
 const before=await(await page.request.get('/api/ledger/accounts/'+account.id+'/activity')).json();
 await page.goto('/');await openWorkspace(page,'Plan ahead');await page.getByRole('button',{name:'Upcoming',exact:true}).click();await page.getByRole('button',{name:'Load upcoming occurrences',exact:true}).click();await page.getByRole('button',{name:'Review '+name+' '+due,exact:true}).click();
 const panel=page.getByRole('region',{name:'Variable bill estimate',exact:true});await expect(panel.getByText('Estimate unavailable',{exact:false})).toBeVisible();
 for(const checkbox of await panel.getByRole('checkbox',{name:'Full bill for',exact:false}).all())await checkbox.check();
 await panel.getByRole('checkbox',{name:'I confirm the selected payments',exact:false}).check();await panel.getByRole('button',{name:'Preview bill estimate',exact:true}).click();
 await expect(panel.getByText('Suggested €10.00.',{exact:false})).toBeVisible();await panel.getByLabel('Amount to accept EUR',{exact:true}).fill('10.50');await panel.getByLabel('Estimate decision reason',{exact:true}).fill('Synthetic complete comparable bills');
 await page.route('**/api/forecast/commitments/estimates/decision',async route=>{await route.fetch();await route.abort('failed');},{times:1});
 await panel.getByRole('button',{name:'Accept amount for this occurrence',exact:true}).click();await expect(panel.getByRole('button',{name:'Recover estimate decision',exact:true})).toBeVisible();await panel.getByRole('button',{name:'Recover estimate decision',exact:true}).click();
 await expect(panel.getByRole('status')).toContainText('Due date retained');await expect(panel.getByText('Current forecast: €10.50 due '+due,{exact:false})).toBeVisible();
 const after=await(await page.request.get('/api/ledger/accounts/'+account.id+'/activity')).json();expect(after).toEqual(before);
 const saved=await(await page.request.get('/api/forecast/commitments/estimates?id='+encodeURIComponent(target))).json();expect(saved.history).toHaveLength(1);expect(saved.history[0].decision.acceptedMinor).toBe(1050);
 await page.reload();await openWorkspace(page,'Plan ahead');await page.getByRole('button',{name:'Upcoming',exact:true}).click();await page.getByRole('button',{name:'Load upcoming occurrences',exact:true}).click();await page.getByRole('button',{name:'Review '+name+' '+due,exact:true}).click();
 await expect(page.getByRole('region',{name:'Estimate decision history'})).toBeVisible();
 await post('/api/ledger/accounts/'+account.id+'/activity',{revision:accountRevision,row:{reference:'actual-'+suffix,date:today,description:'Synthetic latest bill',amountEuro:'-11.25',status:'BOOKED',kind:'ACTIVITY'},source:'Synthetic receipt',acknowledgedOverlap:true});accountRevision++;
 const paidRows=await(await page.request.get('/api/ledger/accounts/'+account.id+'/activity')).json();const paid=paidRows.find((e:{reference:string})=>e.reference==='actual-'+suffix);
 expect((await page.request.put('/api/ledger/review/activity/'+paid.id,{data:{revision:accountRevision,categoryId:category.id,state:'CONFIRMED',reason:'Synthetic actual',offerRule:false}})).ok()).toBeTruthy();accountRevision++;
 const current=await(await page.request.get('/api/forecast/commitments')).json();await post('/api/forecast/commitments/occurrence',{revision:current.state.revision,operationId:crypto.randomUUID(),reason:'Synthetic settle estimate',occurrenceId:target,date:null,amountEuro:null,skip:false,entryId:paid.id,action:'MATCH',accountRevision});
 await panel.getByRole('button',{name:'Refresh estimate evidence',exact:true}).click();await panel.getByRole('region',{name:'Estimate decision history'}).locator('summary').click();await expect(panel.getByText('Matched actual €11.25; actual minus this decision €0.75',{exact:true})).toBeVisible();
 expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBeTruthy();await page.screenshot({path:info.outputPath('variable-bill-estimate.png'),fullPage:true});
});
