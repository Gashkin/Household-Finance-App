import {test,expect} from '@playwright/test';

test('backgrounding the HTTPS workspace removes the signed-in view and locks the session',async({page,request,baseURL})=>{
  let unlocked=true, locks=0;
  await page.route('https://home.test/**',async route=>{
    const url=new URL(route.request().url());
    if(url.pathname==='/api/workspace/status') return route.fulfill({json:{configured:true,unlocked}});
    if(url.pathname==='/api/access/me') return route.fulfill({json:{id:'owner',username:'owner',roles:['ADMIN'],custodian:true,canRead:true,canEdit:true,scope:'LIMITED_OR_UNCERTAIN',modules:[]}});
    if(url.pathname==='/api/workspace/presence')return route.fulfill({status:204});
    if(url.pathname==='/api/workspace/lock'){locks++;unlocked=false;return route.fulfill({status:200,body:''});}
    if(url.pathname.startsWith('/api/')) return route.fulfill({status:403,body:'Unavailable'});
    const response=await request.get(baseURL+url.pathname+url.search);
    return route.fulfill({response});
  });
  await page.goto('https://home.test/');
  await expect(page.getByText('Signed in as owner')).toBeVisible();
  await page.evaluate(()=>{
    Object.defineProperty(document,'visibilityState',{configurable:true,value:'hidden'});
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect(page.getByRole('button',{name:'Unlock workspace'})).toBeVisible();
  await expect(page.getByText('Signed in as owner')).toHaveCount(0);
  await expect.poll(()=>locks).toBeGreaterThan(0);
  await page.reload();
  await expect(page.getByRole('button',{name:'Unlock workspace'})).toBeVisible();
});

test('failed background revocation locks new tabs and retries on resume',async({page,context,request,baseURL})=>{
  let unlocked=true, reachable=false, attempts=0;
  await context.route('https://home.test/**',async route=>{
    const url=new URL(route.request().url());
    if(url.pathname==='/api/workspace/status')return route.fulfill({json:{configured:true,unlocked}});
    if(url.pathname==='/api/access/me')return route.fulfill({json:{id:'owner',username:'owner',roles:['ADMIN'],custodian:true,canRead:true,canEdit:true,scope:'LIMITED_OR_UNCERTAIN',modules:[]}});
    if(url.pathname==='/api/workspace/presence')return route.fulfill({status:204});
    if(url.pathname==='/api/workspace/lock'){
      attempts++;
      if(!reachable)return route.abort('internetdisconnected');
      unlocked=false;return route.fulfill({status:200,body:''});
    }
    const response=await request.get(baseURL+url.pathname+url.search);
    return route.fulfill({response});
  });
  await page.goto('https://home.test/');
  await expect(page.getByText('Signed in as owner')).toBeVisible();
  await page.evaluate(()=>{
    Object.defineProperty(document,'visibilityState',{configurable:true,value:'hidden'});
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect(page.getByRole('button',{name:'Unlock workspace'})).toBeVisible();
  const other=await context.newPage();await other.goto('https://home.test/');
  await expect(other.getByRole('button',{name:'Unlock workspace'})).toBeVisible();
  await expect(other.getByText('Signed in as owner')).toHaveCount(0);
  const previous=attempts;reachable=true;
  await page.evaluate(()=>{
    Object.defineProperty(document,'visibilityState',{configurable:true,value:'visible'});
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await expect.poll(()=>attempts).toBeGreaterThan(previous);
  await expect.poll(()=>unlocked).toBe(false);
});
