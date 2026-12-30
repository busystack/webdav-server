import { chromium } from 'playwright';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';

const base = process.env.BUSYSTACK_BROWSER_URL;
assert.match(base, /^https:\/\/localhost:\d+\/team$/);
const password = randomBytes(24).toString('hex');
const username = 'local-admin';
const code = readFileSync('/fixture/code', 'utf8').trim();
assert.ok(/^[a-zA-Z0-9_-]{43}$/.test(code));
const browser = await chromium.launch({headless: true});
let stage = 'setup';
const context = await browser.newContext();
const page = await context.newPage();
page.setDefaultTimeout(15000);
page.on('response', response => {
  if (response.status() >= 400) console.log('Browser HTTP status', response.status(), 'during', stage);
});
const click = name => page.getByRole('button', {name, exact: true}).click();
const arrives = path => page.waitForURL(url => url.pathname === '/team' + path);
const submit = async (name,path) => Promise.all([arrives(path),click(name)]);
const session = async () => (await context.cookies()).find(cookie => cookie.name === 'JSESSIONID')?.value;
async function login(enroll) {
  stage = enroll ? 'enrollment' : 'returning sign-in';
  await page.locator('#username').fill(username);
  await page.locator('#password').fill(password);
  await submit('Sign in','/auth/continue');
  const first = await session();
  assert.ok(first);
  if (enroll) {
    await click('Create passkey');
    await page.locator('#security-status').filter({hasText: 'Passkey saved.'}).waitFor();
  }
  await Promise.all([page.waitForURL(url => !url.pathname.endsWith('/auth/continue')
    && !url.pathname.endsWith('/login')), click('Verify and continue')]);
  const second = await session();
  assert.ok(second && first !== second);
  await page.getByRole('heading', {name:'My account',exact:true}).waitFor();
  console.log('Passed',stage);
}
async function issue(digest) {
  stage = digest ? 'Digest issuance' : 'Basic issuance';
  const url = digest ? '/credentials/digest' : '/credentials';
  await page.goto(base+'/security/credentials/new');
  const form = page.locator('form[action$="'+url+'"]');
  await form.locator('[name=label]').fill(digest ? 'Browser Digest' : 'Browser Basic');
  await Promise.all([arrives(url), form.locator('button').click()]);
  const pair = await page.locator('section[role=status] code').allTextContents();
  assert.ok(pair.length === 2 && pair.every(v => /^[a-zA-Z0-9._-]+$/.test(v)));
  return pair;
}
// Supply credentials through stdin so process listings and qualification logs remain public-safe.
function dav(pair,digest=false,method='PROPFIND',path='/',content='') {
  stage=(digest?'Digest ':'Basic ')+method;
  const args=['--silent','--show-error','--config','-','--cacert','/fixture/ca.pem',
    '--max-time','30',digest?'--digest':'--basic','-X',method,
    '--write-out','\n%{http_code}',base+'/dav'+path];
  if (method==='PROPFIND') args.push('-H','Depth: 0');
  if (content) args.push('--data-binary',content,'-H','Content-Type: '+(content.startsWith('<')?'application/xml':content.startsWith('BEGIN:VCARD')?'text/vcard':'application/octet-stream'));
  const result=spawnSync('curl',args,{input:'user = "'+pair.join(':')+'"\n',encoding:'utf8'});
  assert.equal(result.status,0);
  return {status:Number(result.stdout.slice(-3)),body:result.stdout.slice(0,-4)};
}
async function revoke(label) {
  stage='revocation';
  await page.goto(base+'/security/credentials');
  const form=page.locator('form[action$="/revoke"]').filter({hasText:label});
  await form.getByRole('button',{name:'Revoke access'}).click();
  await form.waitFor({state:'detached'});
}
try {
  const cdp = await context.newCDPSession(page);
  await cdp.send('WebAuthn.enable');
  await cdp.send('WebAuthn.addVirtualAuthenticator', {options:{
    protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,
    isUserVerified:true,automaticPresenceSimulation:true}});
  assert.equal((await page.goto(base+'/help/setup')).status(),200);
  assert.equal((await page.goto(base+'/setup')).status(),200);
  for (const [key,value] of Object.entries({code,username,password,confirmation:password}))
    await page.locator('#setup-'+key).fill(value);
  await submit('Create administrator account','/login');
  assert.equal(await page.locator('a[href*="/oauth2/authorization/"]').count(),0);
  await login(true);
  await submit('Sign out','/login');
  await login(false);
  stage='administrator controls';
  const form=page.locator('form[action$="/admin/accounts"]');
  await form.locator('[name=username]').fill('new-user');
  await form.locator('[name=displayName]').fill('New account');
  await form.locator('[name=password]').fill(randomBytes(24).toString('hex'));
  await submit('Create account','/admin');
  stage='group administration';
  await page.locator('form[action$="/admin/groups"] [name=name]').fill('Fixture group');
  await click('Create group');
  const group=await page.locator('p[role=status] code').textContent();
  assert.ok(/^[0-9a-f-]{36}$/.test(group));
  for(const operation of ['add','remove']) {
    const form=page.locator('form[action$="/admin/groups/members"]');
    await form.locator('[name=group]').fill(group);
    await form.locator('[name=username]').fill('new-user');
    await form.locator('select').selectOption(operation);
    await Promise.all([page.waitForResponse(r=>r.request().method()==='POST' &&
      r.url().endsWith('/admin/groups/members') && r.status()===302),click('Save membership')]);
    await page.getByText('Membership saved.',{exact:true}).waitFor();
  }
  const disable=page.locator('form[action$="/admin/accounts/disable"]');
  await disable.locator('[name=username]').fill('new-user');
  await disable.locator('[name=confirmed]').check();
  await click('Disable account');
  await page.getByText('Account disabled.',{exact:true}).waitFor();
  const basic=await issue(false);
  const digest=await issue(true);
  stage='authenticated resource access';
  assert.equal(dav([username,password]).status,401);
  assert.equal((await context.request.fetch(base+'/dav/',{method:'PROPFIND',headers:{Depth:'0'}})).status(),401);
  assert.equal(dav(basic).status,207);
  assert.equal(dav(digest,true).status,207);
  await resourceLifecycle(basic,digest);
  await revoke('Browser Basic');
  assert.equal(dav(basic).status,401);
  assert.equal(dav(digest,true).status,207);
  await revoke('Browser Digest');
  assert.equal(dav(digest,true).status,401);
  console.log('Packaged standalone account and DAV workflows passed in Chromium',browser.version());
} catch (error) {
  console.error('Failed during',stage,error.name,error.operator || '',Number.isInteger(error.actual) ? error.actual : '');
  process.exitCode=1;
} finally {
  await browser.close();
}

async function resourceLifecycle(basic,digest) {
  const content='Sample content for the packaged service';
  assert.equal(dav(basic,false,'MKCOL','/test/').status,201);
  assert.equal(dav(basic,false,'PUT','/test/item',content).status,201);
  const read=dav(digest,true,'GET','/test/item');
  assert.equal(read.status,200);
  assert.ok(read.body===content);
  assert.equal(dav(basic,false,'DELETE','/test/item').status,204);
  assert.equal(dav(digest,true,'GET','/test/item').status,404);
  assert.equal(dav(basic,false,'DELETE','/test/').status,204);
}
